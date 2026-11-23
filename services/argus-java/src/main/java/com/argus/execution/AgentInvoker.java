package com.argus.execution;

import com.argus.common.ApiException;
import com.argus.credentials.CredentialService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 调用被测 Agent 的单次能力。
 *
 * <p>这个类只负责"发一次请求并如实分类结果"，不做状态迁移、不写库、不重试调度——
 * 那些属于编排层。分开的理由：重试次数、取消、代际隔离都可以单独测试，
 * 而不用起数据库或网络。
 *
 * <p>与 Python 侧对齐的硬约束：
 * <ul>
 *   <li>`traceparent` 必须按 W3C 格式传播（`00-<32hex>-<16hex>-01`）；</li>
 *   <li>3xx / 202 / 204 一律视为 `INVALID_RESPONSE`，不接受"稍后才有结果"；</li>
 *   <li>远端响应必须是 JSON 对象；配了 `response_mapping.answer_path` 时按路径取非空文本；</li>
 *   <li>错误信息不得携带凭据明文。</li>
 * </ul>
 */
@Component
public class AgentInvoker {

    public static final String CODE_TIMEOUT = "TIMEOUT";
    public static final String CODE_NETWORK = "NETWORK_ERROR";
    public static final String CODE_INVALID_RESPONSE = "INVALID_RESPONSE";
    public static final String CODE_HTTP_ERROR = "HTTP_ERROR";
    public static final String CODE_RATE_LIMITED = "RATE_LIMITED";
    public static final String CODE_CREDENTIAL = "CREDENTIAL_UNAVAILABLE";
    public static final String CODE_REQUEST_BUILD = "REQUEST_BUILD_FAILED";

    /** Manifest 中与执行相关的部分（一次解析，多次调用）。 */
    public record Profile(
            String endpoint,
            String method,
            Map<String, String> requestMapping,
            Map<String, Object> responseMapping,
            String credentialId,
            Map<String, Object> httpAuth,
            List<Map<String, Object>> httpHeaders,
            double timeoutSeconds,
            int maxRetries) {
    }

    public record AttemptOutcome(
            int attemptNo,
            String status,
            Integer httpStatus,
            String errorCode,
            int durationMs,
            String traceparent,
            OffsetDateTime startedAt,
            OffsetDateTime finishedAt) {
    }

    public record Outcome(
            boolean success,
            Map<String, Object> output,
            String errorCode,
            String errorMessage,
            Integer httpStatus,
            Integer durationMs,
            String traceId,
            List<AttemptOutcome> attempts) {
    }

    private final ObjectMapper mapper;
    private final CredentialService credentials;
    private final SecureRandom random = new SecureRandom();
    private final HttpClient client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public AgentInvoker(ObjectMapper mapper, CredentialService credentials) {
        this.mapper = mapper;
        this.credentials = credentials;
    }

    /**
     * 按冻结规格执行一条测试用例。
     *
     * @param profile 冻结的调用参数
     * @param input   DatasetItem.input（不包含 expected_output，避免泄题）
     */
    public Outcome invoke(Profile profile, JsonNode input) {
        String traceId = hex(16);
        String spanId = hex(8);
        String traceparent = "00-" + traceId + "-" + spanId + "-01";

        Map<String, Object> payload;
        Map<String, String> headers;
        try {
            payload = buildPayload(profile.requestMapping(), input);
            headers = buildHeaders(profile, traceparent);
        } catch (ApiException e) {
            return new Outcome(false, null, e.code(), e.getMessage(), null, 0, traceId, List.of());
        }

        List<AttemptOutcome> attempts = new ArrayList<>();
        String lastCode = null;
        String lastMessage = null;
        Integer lastStatus = null;
        long totalStart = System.nanoTime();

        int maxAttempts = Math.max(1, profile.maxRetries() + 1);
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            OffsetDateTime startedAt = OffsetDateTime.now(ZoneOffset.UTC);
            long start = System.nanoTime();
            try {
                HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(profile.endpoint()))
                        .timeout(Duration.ofMillis((long) (profile.timeoutSeconds() * 1000)))
                        .header("Content-Type", "application/json");
                // 逐个添加而非 headers(varargs)：后者对重复/受限 Header 的报错更难定位。
                headers.forEach(builder::header);
                HttpRequest request = builder
                        .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(payload)))
                        .build();
                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                int durationMs = elapsedMs(start);
                int status = response.statusCode();
                lastStatus = status;

                if (status >= 300 && status < 400 || status == 202 || status == 204) {
                    lastCode = CODE_INVALID_RESPONSE;
                    lastMessage = "要求一次性同步 JSON 响应；重定向/异步/空响应被拒绝（HTTP " + status + "）";
                    attempts.add(attempt(attempt, "failed", status, lastCode, durationMs, traceparent, startedAt));
                    break; // 结构性问题重试不会自愈
                } else if (status == 429) {
                    lastCode = CODE_RATE_LIMITED;
                    lastMessage = "远端限流（HTTP 429）";
                    attempts.add(attempt(attempt, "failed", status, lastCode, durationMs, traceparent, startedAt));
                } else if (status >= 500) {
                    lastCode = CODE_HTTP_ERROR;
                    lastMessage = "远端错误（HTTP " + status + "）";
                    attempts.add(attempt(attempt, "failed", status, lastCode, durationMs, traceparent, startedAt));
                } else if (status >= 400) {
                    lastCode = CODE_HTTP_ERROR;
                    lastMessage = "远端拒绝（HTTP " + status + "）";
                    attempts.add(attempt(attempt, "failed", status, lastCode, durationMs, traceparent, startedAt));
                    break; // 4xx 除 429 外重试无意义
                } else {
                    try {
                        Map<String, Object> output = parseOutput(response.body(), profile.responseMapping());
                        attempts.add(attempt(attempt, "succeeded", status, null, durationMs, traceparent, startedAt));
                        return new Outcome(
                                true, output, null, null, status, elapsedMs(totalStart), traceId, attempts);
                    } catch (ApiException e) {
                        lastCode = e.code();
                        lastMessage = e.getMessage();
                        attempts.add(attempt(attempt, "failed", status, lastCode, durationMs, traceparent, startedAt));
                        break; // 响应结构问题重试不会自愈
                    }
                }
            } catch (java.net.http.HttpTimeoutException e) {
                lastCode = CODE_TIMEOUT;
                lastMessage = "调用超时（" + profile.timeoutSeconds() + "s）";
                attempts.add(attempt(attempt, "timed_out", null, lastCode, elapsedMs(start), traceparent, startedAt));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                lastCode = CODE_NETWORK;
                lastMessage = "调用被中断";
                attempts.add(attempt(attempt, "failed", null, lastCode, elapsedMs(start), traceparent, startedAt));
                break;
            } catch (Exception e) {
                lastCode = CODE_NETWORK;
                lastMessage = "无法连接远端: " + e.getClass().getSimpleName();
                attempts.add(attempt(attempt, "failed", null, lastCode, elapsedMs(start), traceparent, startedAt));
            }

            if (attempt < maxAttempts) {
                sleepBackoff(attempt);
            }
        }
        return new Outcome(
                false, null, lastCode, lastMessage, lastStatus, elapsedMs(totalStart), traceId, attempts);
    }

    // ---- 请求构造 ----

    /** 与 Python {@code map_request} 一致：以 {"input": item} 为根，按点路径取值。 */
    Map<String, Object> buildPayload(Map<String, String> mapping, JsonNode input) {
        JsonNode root = mapper.createObjectNode().set("input", input);
        Map<String, Object> payload = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : mapping.entrySet()) {
            JsonNode value = resolve(root, entry.getValue());
            if (value == null) {
                throw ApiException.badRequest(
                        CODE_REQUEST_BUILD,
                        "request_mapping 路径不存在: " + entry.getValue() + "（字段 " + entry.getKey() + "）");
            }
            payload.put(entry.getKey(), mapper.convertValue(value, Object.class));
        }
        return payload;
    }

    private JsonNode resolve(JsonNode root, String path) {
        JsonNode current = root;
        for (String part : path.split("\\.")) {
            if (current == null || !current.isObject()) {
                return null;
            }
            current = current.get(part);
        }
        return current;
    }

    private Map<String, String> buildHeaders(Profile profile, String traceparent) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("traceparent", traceparent);

        String scheme = profile.httpAuth() == null
                ? (profile.credentialId() == null ? "none" : "bearer")
                : String.valueOf(profile.httpAuth().get("scheme"));

        Map<String, Object> secret = null;
        if (!"none".equals(scheme)) {
            if (profile.credentialId() == null) {
                throw new ApiException(409, CODE_CREDENTIAL, "认证方式需要凭据，但版本未绑定 credential_id");
            }
            try {
                secret = credentials.resolveSecret(profile.credentialId());
            } catch (ApiException e) {
                throw new ApiException(409, CODE_CREDENTIAL, "凭据不可用: " + e.getMessage());
            }
        }

        if (secret != null) {
            switch (scheme) {
                case "bearer" -> headers.put("Authorization", "Bearer " + secret.get("token"));
                case "basic" -> {
                    String raw = secret.get("username") + ":" + secret.get("password");
                    headers.put(
                            "Authorization",
                            "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8)));
                }
                case "api_key" -> {
                    String headerName = String.valueOf(profile.httpAuth().get("header_name"));
                    String prefix = profile.httpAuth().get("prefix") == null
                            ? ""
                            : String.valueOf(profile.httpAuth().get("prefix"));
                    headers.put(headerName, prefix + secret.get("key"));
                }
                default -> throw new ApiException(400, CODE_CREDENTIAL, "不支持的认证方式: " + scheme);
            }
        }

        for (Map<String, Object> raw : profile.httpHeaders() == null ? List.<Map<String, Object>>of() : profile.httpHeaders()) {
            String name = String.valueOf(raw.get("name"));
            if (headers.keySet().stream().anyMatch(key -> key.equalsIgnoreCase(name))) {
                throw ApiException.badRequest(CODE_REQUEST_BUILD, "Header 与运行时头冲突: " + name);
            }
            if (raw.get("value") != null) {
                headers.put(name, String.valueOf(raw.get("value")));
            } else {
                Map<String, Object> ref = credentials.resolveSecret(String.valueOf(raw.get("credential_id")));
                String prefix = raw.get("prefix") == null ? "" : String.valueOf(raw.get("prefix"));
                headers.put(name, prefix + ref.get("token"));
            }
        }
        return headers;
    }

    private Map<String, Object> parseOutput(String body, Map<String, Object> responseMapping) {
        JsonNode node;
        try {
            node = mapper.readTree(body);
        } catch (Exception e) {
            throw new ApiException(422, CODE_INVALID_RESPONSE, "远端响应不是合法 JSON");
        }
        if (node == null || !node.isObject()) {
            throw new ApiException(422, CODE_INVALID_RESPONSE, "远端响应必须是 JSON 对象");
        }
        Map<String, Object> output = mapper.convertValue(node, new com.fasterxml.jackson.core.type.TypeReference<>() {
        });
        if (responseMapping == null || responseMapping.get("answer_path") == null) {
            return output;
        }
        String path = String.valueOf(responseMapping.get("answer_path"));
        JsonNode value = resolve(node, path);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new ApiException(422, CODE_INVALID_RESPONSE, "冻结的 answer_path 未取到非空文本: " + path);
        }
        output.put("answer", value.asText());
        return output;
    }

    private static AttemptOutcome attempt(
            int no, String status, Integer httpStatus, String code, int durationMs, String traceparent, OffsetDateTime start) {
        return new AttemptOutcome(no, status, httpStatus, code, durationMs, traceparent, start, OffsetDateTime.now(ZoneOffset.UTC));
    }

    private void sleepBackoff(int attempt) {
        try {
            Thread.sleep(Math.min(1000L, 100L * attempt));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private String hex(int bytes) {
        byte[] buffer = new byte[bytes];
        random.nextBytes(buffer);
        return HexFormat.of().formatHex(buffer);
    }

    private static int elapsedMs(long startNanos) {
        return (int) Math.min(Integer.MAX_VALUE, (System.nanoTime() - startNanos) / 1_000_000);
    }
}
