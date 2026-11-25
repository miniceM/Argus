package com.argus.demo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * OpenAI 兼容的 Chat Completions 客户端。
 *
 * <p>只支持最小闭环（单轮 user 消息 + 取首条回复 + usage），刻意不引入任何 SDK：
 * demo 要证明的是"Java 服务能把一次 LLM 调用完整地上报成 trace"，不是再做一层框架。
 *
 * <p>离线模式（{@code demo.llm.fake=true} 或没配 key）：返回固定话术，usage 按字符数估算。
 * 这样没 LLM 凭据也能验证 trace 链路，不至于把"没 key"和"上报坏了"混在一起排查。
 */
@Component
public class LlmClient {

    /** 一次完成结果。fake=true 表示内容是按规则生成的，不代表真实模型输出。 */
    public record Completion(String content, int inputTokens, int outputTokens, String model, boolean fake) {
    }

    /** LLM 调用失败。message 已脱敏，不含 api key 与完整响应体。 */
    public static class LlmException extends RuntimeException {
        private final int downstreamStatus;

        public LlmException(int downstreamStatus, String message) {
            super(message);
            this.downstreamStatus = downstreamStatus;
        }

        public int downstreamStatus() {
            return downstreamStatus;
        }
    }

    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final double temperature;
    private final int maxTokens;
    private final Duration timeout;
    private final boolean fake;

    public LlmClient(
            ObjectMapper mapper,
            @Value("${demo.llm.base-url}") String baseUrl,
            @Value("${demo.llm.api-key:}") String apiKey,
            @Value("${demo.llm.model}") String model,
            @Value("${demo.llm.temperature:0.2}") double temperature,
            @Value("${demo.llm.max-tokens:256}") int maxTokens,
            @Value("${demo.llm.timeout-seconds:60}") long timeoutSeconds,
            @Value("${demo.llm.fake:false}") boolean fake) {
        this.mapper = mapper;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = model;
        this.temperature = temperature;
        this.maxTokens = maxTokens;
        this.timeout = Duration.ofSeconds(timeoutSeconds);
        this.fake = fake || this.apiKey.isEmpty();
    }

    public boolean fake() {
        return fake;
    }

    public boolean configured() {
        return !fake;
    }

    public String model() {
        return model;
    }

    public Completion complete(String message) {
        if (fake) {
            return fakeCompletion(message);
        }
        String body;
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("model", model);
            payload.put("messages", List.of(Map.of("role", "user", "content", message)));
            payload.put("temperature", temperature);
            payload.put("max_tokens", maxTokens);
            body = mapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new LlmException(0, "请求体序列化失败: " + e.getMessage());
        }

        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/chat/completions"))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (java.net.http.HttpTimeoutException e) {
            throw new LlmException(0, "LLM 调用超时（" + timeout.toSeconds() + "s）");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException(0, "LLM 调用被中断");
        } catch (Exception e) {
            // 不把异常 message 直接抛给调用方：可能带 URL/凭据片段
            throw new LlmException(0, "无法连接 LLM: " + e.getClass().getSimpleName());
        }

        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            // 只留截断片段，避免把网关回显的敏感头带进日志/响应
            String snippet = response.body() == null ? "" : response.body().substring(0, Math.min(200, response.body().length()));
            throw new LlmException(response.statusCode(), "LLM 返回 HTTP " + response.statusCode() + ": " + snippet);
        }

        try {
            JsonNode root = mapper.readTree(response.body());
            JsonNode choice = root.path("choices").path(0).path("message").path("content");
            String content = choice.isMissingNode() || choice.isNull() ? "" : choice.asText();
            int inputTokens = root.path("usage").path("prompt_tokens").asInt(0);
            int outputTokens = root.path("usage").path("completion_tokens").asInt(0);
            String usedModel = root.path("model").asText(model);
            if (content.isBlank()) {
                throw new LlmException(0, "LLM 响应缺少 choices[0].message.content");
            }
            return new Completion(content, inputTokens, outputTokens, usedModel, false);
        } catch (LlmException e) {
            throw e;
        } catch (Exception e) {
            throw new LlmException(0, "LLM 响应不是预期 JSON: " + e.getClass().getSimpleName());
        }
    }

    /** 固定话术 + 估算 usage：便于在没有 LLM 凭据时验证 trace 链路。 */
    private Completion fakeCompletion(String message) {
        String reply = "（离线演示）收到：" + message + "。这条回复由 demo 生成，trace 已真实上报。";
        int inputTokens = Math.max(1, message.length() / 2);
        int outputTokens = Math.max(1, reply.length() / 2);
        return new Completion(reply, inputTokens, outputTokens, model, true);
    }
}
