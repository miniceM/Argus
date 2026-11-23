package com.argus.execution;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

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
        assumeTrue(baseUrl != null && !baseUrl.isBlank(), "仅在跨实现对拍时运行（-Dparity.agent.url=...）");

        Path casesPath = Path.of(System.getProperty("parity.cases"));
        Path outPath = Path.of(System.getProperty("parity.output"));
        ObjectMapper mapper = new ObjectMapper();

        JsonNode cases = mapper.readTree(Files.readString(casesPath));
        Map<String, String> mapping = new LinkedHashMap<>();
        cases.get("request_mapping").fields().forEachRemaining(
                entry -> mapping.put(entry.getKey(), entry.getValue().asText()));
        double timeoutSeconds = cases.path("timeout_seconds").asDouble(10);
        int maxRetries = cases.path("max_retries").asInt(0);

        // 无认证场景：scheme=none 时不会触碰 CredentialService，可传 null。
        AgentInvoker invoker = new AgentInvoker(mapper, null);

        List<Map<String, Object>> results = new ArrayList<>();
        for (JsonNode item : cases.withArray("cases")) {
            String name = item.path("name").asText();
            JsonNode input = item.get("input");
            AgentInvoker.Profile profile = new AgentInvoker.Profile(
                    baseUrl, "POST", mapping, null, null, null, List.of(), timeoutSeconds, maxRetries);

            AgentInvoker.Outcome outcome = invoker.invoke(profile, input);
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
}
