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
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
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
            int maxRetries,
            String agentVersion,
            boolean isIdempotent,
            int rateLimitPerMinute) {

        /** 兼容旧调用：未声明执行策略时按"非幂等、不限流"处理。 */
        public Profile(
                String endpoint,
                String method,
                Map<String, String> requestMapping,
                Map<String, Object> responseMapping,
                String credentialId,
                Map<String, Object> httpAuth,
                List<Map<String, Object>> httpHeaders,
                double timeoutSeconds,
                int maxRetries) {
            this(endpoint, method, requestMapping, responseMapping, credentialId, httpAuth, httpHeaders,
                    timeoutSeconds, maxRetries, null, false, 0);
        }
    }

    /**
     * 单条执行项的运行上下文：用于构造 {@code X-Eval-*} 与 {@code Idempotency-Key} 头。
     *
     * <p>这些头属于"同一条执行项"的事实，不属于 Manifest 级参数，所以单独传，
     * 避免把每项都要变的标识塞进按 Launch 缓存的 Profile。
     */
    public record ItemContext(String launchId, String itemId, String datasetItemId) {
    }

    /** 可注入的休眠器：正式运行用 {@link Thread#sleep}，测试可传空实现跳过退避。 */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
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
    private final Sleeper sleeper;
    private final Map<String, MinuteRateLimiter> limiters = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final HttpClient client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(10))
            // 固定 HTTP/1.1：JDK 默认对明文地址尝试 h2c 升级（发送 Upgrade / HTTP2-Settings），
            // uvicorn(h11) 会把它判成 "Unsupported upgrade request" 并丢弃请求体，
            // 表现为被测 Agent 返回 422。Python 侧 httpx 只发 HTTP/1.1，这里必须对齐。
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    /** 容器入口：显式标注，避免与测试用的三参构造器让 Spring 无法判断该用哪个。 */
    @Autowired
    public AgentInvoker(ObjectMapper mapper, CredentialService credentials) {
        this(mapper, credentials, Thread::sleep);
    }

    /** 测试入口：注入休眠器，避免退避等待拖慢用例。 */
    AgentInvoker(ObjectMapper mapper, CredentialService credentials, Sleeper sleeper) {
        this.mapper = mapper;
        this.credentials = credentials;
        this.sleeper = sleeper;
    }

    /**
     * 按冻结规格执行一条测试用例。
     *
     * @param profile 冻结的调用参数
     * @param input   DatasetItem.input（不包含 expected_output，避免泄题）
     */
    public Outcome invoke(Profile profile, JsonNode input) {
        return invoke(profile, input, null);
    }

    /**
     * 带执行项上下文的调用：额外传播 {@code X-Eval-*} 与 {@code Idempotency-Key}。
     *
     * <p>与 Python worker 一致的四项：Launch、DatasetItem、AgentVersion 与
     * {@code argus:<item_id>} 幂等键——远端 Agent 若按幂等键去重，缺了这些头就无法与
     * Python 代行为对齐。
     */
    public Outcome invoke(Profile profile, JsonNode input, ItemContext context) {
        String traceId = hex(16);
        String spanId = hex(8);
        String traceparent = "00-" + traceId + "-" + spanId + "-01";

        Map<String, Object> payload;
        Map<String, String> headers;
        try {
            payload = buildPayload(profile.requestMapping(), input);
            headers = buildHeaders(profile, traceparent, context);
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
            Integer retryAfterSeconds = null;
            try {
                acquireRatePermit(profile);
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
                    // 与 Python 一致：Retry-After 只认纯数字秒；日期格式忽略，退回指数退避。
                    retryAfterSeconds = parseRetryAfterSeconds(
                            response.headers().firstValue("retry-after").orElse(null));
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
                // 与 Python 一致：超时不代表未执行。非幂等调用重试可能造成重复副作用，
                // 只有显式声明 is_idempotent 才重试。
                if (!profile.isIdempotent()) {
                    break;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                lastCode = CODE_NETWORK;
                lastMessage = "调用被中断";
                attempts.add(attempt(attempt, "failed", null, lastCode, elapsedMs(start), traceparent, startedAt));
                break;
            } catch (IllegalStateException e) {
                // 限流等待被中断（取消/关停），按网络错误归类且不再重试。
                lastCode = CODE_NETWORK;
                lastMessage = "调用被中断: " + e.getMessage();
                attempts.add(attempt(attempt, "failed", null, lastCode, elapsedMs(start), traceparent, startedAt));
                break;
            } catch (Exception e) {
                lastCode = CODE_NETWORK;
                lastMessage = "无法连接远端: " + e.getClass().getSimpleName();
                attempts.add(attempt(attempt, "failed", null, lastCode, elapsedMs(start), traceparent, startedAt));
            }

            if (attempt < maxAttempts) {
                sleepBackoff(attempt, retryAfterSeconds);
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

    private Map<String, String> buildHeaders(Profile profile, String traceparent, ItemContext context) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("traceparent", traceparent);
        // 运行头与 Python worker 一致：远端若按这些头做关联或幂等去重，缺一个就少一份证据。
        if (context != null) {
            headers.put("X-Eval-Launch-Id", context.launchId());
            headers.put("X-Eval-Dataset-Item-Id", context.datasetItemId());
            headers.put("Idempotency-Key", "argus:" + context.itemId());
            if (profile.agentVersion() != null && !profile.agentVersion().isBlank()) {
                headers.put("X-Eval-Agent-Version", profile.agentVersion());
            }
        }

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

    /**
     * 退避与 Python 一致：5xx / 连接错误按 {@code min(2^(attempt-1), 5)} 秒；429 优先用
     * {@code Retry-After} 的秒数（只认纯数字，与 Python 的 {@code isdigit} 判断一致）。
     *
     * <p>{@code Retry-After} 不设上限：远端要等多久就等多久，但受单次调用 timeout 之外没有
     * 额外保护——若需要，应由部署侧限制远端可控值，而不是在这里悄悄改语义。
     */
    private void sleepBackoff(int attempt, Integer retryAfterSeconds) {
        long millis = retryAfterSeconds != null
                ? retryAfterSeconds * 1000L
                : Math.min(1L << Math.min(attempt - 1, 10), 5) * 1000L;
        try {
            sleeper.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** {@code Retry-After} 只认纯数字秒；HTTP-date 形式与 Python 一致地忽略。 */
    static Integer parseRetryAfterSeconds(String raw) {
        if (raw == null) {
            return null;
        }
        String cleaned = raw.trim();
        if (cleaned.isEmpty() || !cleaned.chars().allMatch(Character::isDigit)) {
            return null;
        }
        try {
            return Integer.parseInt(cleaned);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 每分钟配额：按 Agent 版本（缺省用 endpoint）分桶，超出时阻塞等待窗口。
     *
     * <p>与 Python 的差异见 {@link MinuteRateLimiter}：这里是单 JVM 滑窗，多副本各自计数。
     */
    private void acquireRatePermit(Profile profile) {
        if (profile.rateLimitPerMinute() <= 0) {
            return;
        }
        String key = profile.agentVersion() == null || profile.agentVersion().isBlank()
                ? profile.endpoint()
                : profile.agentVersion();
        limiters.computeIfAbsent(
                key,
                ignored -> new MinuteRateLimiter(profile.rateLimitPerMinute(), System::currentTimeMillis, sleeper))
                .acquire();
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
