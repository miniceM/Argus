package com.argus.execution;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.argus.common.ApiException;
import com.argus.credentials.CredentialService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 执行层对拍的 Java 探针。
 *
 * <p>它不是一个"测试通过/失败"的用例，而是**测量工具**：把 Java 侧对录制型 Agent 发出的
 * 真实请求与结果落成 JSON，交给 {@code scripts/parity_execution.py} 与 Python 侧比较。
 *
 * <p>默认跳过：只有显式传 {@code -Dparity.agent.url} 时才运行，避免污染常规 {@code mvn test}。
 * 输入用例由共享文件提供（Java 与 Python 读同一份），防止两边各写一份而漂移。
 */
class ExecutionParityProbeTest {

    @Test
    @DisplayName("对录制型 Agent 发起真实调用，输出可对拍的结果摘要")
    void probeAgainstRecordingAgent() throws Exception {
        String baseUrl = System.getProperty("parity.agent.url");
        String plainOut = System.getProperty("parity.output");
        assumeTrue(baseUrl != null && !baseUrl.isBlank() && plainOut != null && !plainOut.isBlank(),
                "仅在跨实现对拍时运行（-Dparity.output=...）");

        Path casesPath = Path.of(System.getProperty("parity.cases"));
        Path outPath = Path.of(plainOut);
        ObjectMapper mapper = new ObjectMapper();

        JsonNode cases = mapper.readTree(Files.readString(casesPath));
        Map<String, String> mapping = new LinkedHashMap<>();
        cases.get("request_mapping").fields().forEachRemaining(
                entry -> mapping.put(entry.getKey(), entry.getValue().asText()));
        double timeoutSeconds = cases.path("timeout_seconds").asDouble(10);
        String timeoutOverride = System.getProperty("parity.timeout-seconds");
        if (timeoutOverride != null && !timeoutOverride.isBlank()) {
            timeoutSeconds = Double.parseDouble(timeoutOverride);
        }
        boolean idempotent = Boolean.parseBoolean(System.getProperty("parity.is-idempotent", "false"));
        int maxRetries = cases.path("max_retries").asInt(0);

        // 运行头（X-Eval-* / Idempotency-Key）依赖执行项标识；由共享用例提供，两侧一致。
        JsonNode itemCtx = cases.path("item_context");
        String agentVersion = itemCtx.path("agent_version").asText(null);
        AgentInvoker.ItemContext context = itemCtx.isMissingNode()
                ? null
                : new AgentInvoker.ItemContext(
                        itemCtx.path("launch_id").asText(),
                        itemCtx.path("item_id").asText(),
                        itemCtx.path("dataset_item_id").asText());

        // 无认证场景：scheme=none 时不会触碰 CredentialService，可传 null。
        AgentInvoker invoker = new AgentInvoker(mapper, null);

        List<Map<String, Object>> results = new ArrayList<>();
        for (JsonNode item : cases.withArray("cases")) {
            String name = item.path("name").asText();
            JsonNode input = item.get("input");
            AgentInvoker.Profile profile = new AgentInvoker.Profile(
                    baseUrl, "POST", mapping, null, null, null, List.of(),
                    timeoutSeconds, maxRetries, agentVersion, idempotent, 0);

            AgentInvoker.Outcome outcome = invoker.invoke(profile, input, context);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", name);
            row.put("success", outcome.success());
            row.put("error_code", outcome.errorCode());
            row.put("http_status", outcome.httpStatus());
            row.put("attempts", outcome.attempts().size());
            row.put("attempt_statuses",
                    outcome.attempts().stream().map(AgentInvoker.AttemptOutcome::status).toList());
            row.put("traceparent", outcome.attempts().isEmpty()
                    ? null
                    : outcome.attempts().get(0).traceparent());
            results.add(row);
        }

        Files.writeString(outPath, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of(
                "side", "java",
                "results", results)));
    }

    /**
     * 认证路径探针：用共享用例里的凭据，真实走一遍"凭据 → 出站头"构造。
     *
     * <p>凭据解析本身（存储、解密、启停校验）不属于对拍范围——两侧各有一套且形态不同
     * （Java 存 username/password 自行 base64，Python 的 token 对 basic 就是 base64 串）。
     * 这里用桩返回与真实 {@code resolveSecret} 相同形状的明文，只测两边拼出的最终 Header 是否一致。
     */
    @Test
    @DisplayName("认证路径：对录制型 Agent 发起带凭据的调用")
    void probeAuthHeaders() throws Exception {
        String baseUrl = System.getProperty("parity.agent.url");
        String authOut = System.getProperty("parity.auth-output");
        assumeTrue(baseUrl != null && !baseUrl.isBlank() && authOut != null && !authOut.isBlank(),
                "仅在认证路径对拍时运行（-Dparity.auth-output=...）");

        Path casesPath = Path.of(System.getProperty("parity.cases"));
        Path outPath = Path.of(authOut);
        ObjectMapper mapper = new ObjectMapper();
        JsonNode cases = mapper.readTree(Files.readString(casesPath));

        Map<String, String> mapping = new LinkedHashMap<>();
        cases.get("request_mapping").fields().forEachRemaining(
                entry -> mapping.put(entry.getKey(), entry.getValue().asText()));
        double timeoutSeconds = cases.path("timeout_seconds").asDouble(10);

        // 按共享用例的 credential 段返回明文；形状与 validateSecret 的落库形状一致。
        Map<String, Map<String, Object>> secrets = new LinkedHashMap<>();
        for (JsonNode item : cases.withArray("auth_cases")) {
            JsonNode credential = item.path("credential");
            if (!credential.isMissingNode()) {
                Map<String, Object> secret = new LinkedHashMap<>();
                switch (credential.path("kind").asText()) {
                    case "bearer_token" -> secret.put("token", credential.path("token").asText());
                    case "api_key" -> secret.put("key", credential.path("key").asText());
                    case "basic_auth" -> {
                        secret.put("username", credential.path("username").asText());
                        secret.put("password", credential.path("password").asText());
                    }
                    default -> throw new IllegalStateException("未知凭据 kind");
                }
                secrets.put(credential.path("id").asText(), secret);
            }
        }
        CredentialService stub = new CredentialService(null, null, null, mapper) {
            @Override
            public Map<String, Object> resolveSecret(String id) {
                Map<String, Object> secret = secrets.get(id);
                if (secret == null) {
                    throw ApiException.notFound("CREDENTIAL_NOT_FOUND", "桩中无此凭据: " + id);
                }
                return secret;
            }
        };
        AgentInvoker invoker = new AgentInvoker(mapper, stub);

        // 认证场景只关心头部形状，输入固定用第一条用例。
        JsonNode input = cases.withArray("cases").get(0).get("input");

        List<Map<String, Object>> results = new ArrayList<>();
        for (JsonNode item : cases.withArray("auth_cases")) {
            String name = item.path("name").asText();
            Map<String, Object> httpAuth = item.has("http_auth")
                    ? mapper.convertValue(item.get("http_auth"), new TypeReference<Map<String, Object>>() {
                    })
                    : null;
            List<Map<String, Object>> httpHeaders = new ArrayList<>();
            for (JsonNode header : item.withArray("http_headers")) {
                httpHeaders.add(mapper.convertValue(header, new TypeReference<Map<String, Object>>() {
                }));
            }
            String scheme = httpAuth == null ? "none" : String.valueOf(httpAuth.get("scheme"));
            String credentialId = "none".equals(scheme) ? null : item.path("credential").path("id").asText();

            AgentInvoker.Profile profile = new AgentInvoker.Profile(
                    baseUrl, "POST", mapping, null, credentialId, httpAuth, httpHeaders, timeoutSeconds, 0);
            AgentInvoker.Outcome outcome = invoker.invoke(profile, input);

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", name);
            row.put("success", outcome.success());
            row.put("error_code", outcome.errorCode());
            row.put("http_status", outcome.httpStatus());
            row.put("attempts", outcome.attempts().size());
            results.add(row);
        }

        Files.writeString(outPath, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of(
                "side", "java",
                "results", results)));
    }
}
