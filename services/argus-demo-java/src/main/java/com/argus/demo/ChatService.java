package com.argus.demo;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 一次对话 = 一个 trace，两个 observation。
 *
 * <pre>
 * chat (span, 根)
 * └── llm.completion (generation, 带 model/usage/input/output)
 * </pre>
 *
 * <p>属性名全部用 Langfuse 的 OTel 约定（`langfuse.trace.*` / `langfuse.observation.*`），
 * 非字符串统一序列化成 JSON 串——这是 Langfuse SDK 自己的写法，照抄才不会丢字段。
 *
 * <p>失败也留证据：LLM 报错时把 span 标 ERROR、写 status_message，仍返回 trace_id，
 * 让调用方能去 Langfuse 里看到"这次失败长什么样"，而不是只看到一个 502。
 */
@Service
public class ChatService {

    public record ChatRequest(String message, String sessionId, String userId) {
    }

    public record ChatResult(
            String reply,
            String model,
            int inputTokens,
            int outputTokens,
            String traceId,
            String spanId,
            long latencyMs,
            boolean fakeLlm) {
    }

    /** 已带 trace_id 的业务异常：控制器直接映射成 HTTP 状态，不吞掉可观测线索。 */
    public static class ChatException extends RuntimeException {
        private final int httpStatus;
        private final String traceId;

        public ChatException(int httpStatus, String message, String traceId) {
            super(message);
            this.httpStatus = httpStatus;
            this.traceId = traceId;
        }

        public int httpStatus() {
            return httpStatus;
        }

        public String traceId() {
            return traceId;
        }
    }

    private final Tracer tracer;
    private final SdkTracerProvider provider;
    private final LlmClient llm;
    private final ObjectMapper mapper;
    private final String environment;
    private final String release;

    public ChatService(
            io.opentelemetry.api.OpenTelemetry openTelemetry,
            SdkTracerProvider provider,
            LlmClient llm,
            ObjectMapper mapper,
            @Value("${demo.env:poc}") String environment,
            @Value("${demo.release:demo-java}") String release) {
        this.tracer = openTelemetry.getTracer("com.argus.demo");
        this.provider = provider;
        this.llm = llm;
        this.mapper = mapper;
        this.environment = environment;
        this.release = release;
    }

    public ChatResult chat(ChatRequest request) {
        String message = request.message() == null ? "" : request.message();
        if (message.isBlank()) {
            throw new IllegalArgumentException("message 不能为空");
        }

        long started = System.nanoTime();
        Span root = tracer.spanBuilder("chat").startSpan();
        String traceId = root.getSpanContext().getTraceId();
        String spanId = root.getSpanContext().getSpanId();

        try (Scope ignoredRoot = root.makeCurrent()) {
            root.setAttribute("langfuse.trace.name", "demo-chat");
            root.setAttribute("langfuse.observation.type", "span");
            root.setAttribute("langfuse.environment", environment);
            root.setAttribute("langfuse.release", release);
            root.setAttribute("langfuse.trace.input", json(Map.of("message", message)));
            // 根 span 也写一份 observation 级输入输出：v2 observations 的 input/output 取的是
            // observation 属性，只写 trace.* 时根观测在接口里是空的（实测）。
            root.setAttribute("langfuse.observation.input", json(Map.of("message", message)));
            if (request.sessionId() != null && !request.sessionId().isBlank()) {
                root.setAttribute("session.id", request.sessionId());
            }
            if (request.userId() != null && !request.userId().isBlank()) {
                root.setAttribute("user.id", request.userId());
            }

            Span generation = tracer.spanBuilder("llm.completion").startSpan();
            LlmClient.Completion completion;
            try (Scope ignoredGeneration = generation.makeCurrent()) {
                generation.setAttribute("langfuse.observation.type", "generation");
                generation.setAttribute("langfuse.observation.model.name", llm.model());
                // Langfuse 的摄入以 GenAI 语义约定为主：model / usage 要按 gen_ai.* 写，
                // 只写 langfuse.observation.* 时 modelId 与 usageDetails 会是空的（实测）。
                generation.setAttribute("gen_ai.system", "openai");
                generation.setAttribute("gen_ai.operation.name", "chat");
                generation.setAttribute("gen_ai.request.model", llm.model());
                generation.setAttribute("langfuse.observation.input",
                        json(List.of(Map.of("role", "user", "content", message))));
                try {
                    completion = llm.complete(message);
                } catch (LlmClient.LlmException e) {
                    String reason = e.getMessage();
                    generation.setAttribute("langfuse.observation.level", "ERROR");
                    generation.setAttribute("langfuse.observation.status_message", reason);
                    generation.recordException(e);
                    generation.setStatus(StatusCode.ERROR, reason);
                    root.setAttribute("langfuse.observation.level", "ERROR");
                    root.setAttribute("langfuse.observation.status_message", reason);
                    root.setStatus(StatusCode.ERROR, reason);
                    throw new ChatException(e.downstreamStatus() >= 400 ? 502 : 504, reason, traceId);
                }

                generation.setAttribute("langfuse.observation.output",
                        json(Map.of("role", "assistant", "content", completion.content())));
                generation.setAttribute("langfuse.observation.usage_details",
                        json(Map.of("input", completion.inputTokens(), "output", completion.outputTokens())));
                generation.setAttribute("gen_ai.response.model", completion.model());
                generation.setAttribute("gen_ai.usage.input_tokens", completion.inputTokens());
                generation.setAttribute("gen_ai.usage.output_tokens", completion.outputTokens());
                generation.setAttribute("langfuse.observation.metadata.fake_llm", String.valueOf(completion.fake()));
                generation.setAttribute("langfuse.observation.metadata.latency_ms",
                        String.valueOf(elapsedMs(started)));
            } finally {
                generation.end();
            }

            root.setAttribute("langfuse.trace.output", json(Map.of("reply", completion.content())));
            root.setAttribute("langfuse.observation.output", json(Map.of("reply", completion.content())));

            return new ChatResult(
                    completion.content(),
                    completion.model(),
                    completion.inputTokens(),
                    completion.outputTokens(),
                    traceId,
                    spanId,
                    elapsedMs(started),
                    completion.fake());
        } finally {
            root.end();
            // 立即刷出：否则刚生成的 trace 在 Langfuse 里查不到，容易被误判为"上报失败"
            provider.forceFlush();
        }
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            // 序列化失败不能影响主链路：退化成字符串，至少保留可读线索
            return String.valueOf(value);
        }
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    /** 供 health 展示，避免控制器自己再读一遍配置。 */
    public Map<String, Object> llmStatus() {
        Map<String, Object> llmStatus = new LinkedHashMap<>();
        llmStatus.put("configured", llm.configured());
        llmStatus.put("fake", llm.fake());
        llmStatus.put("model", llm.model());
        return llmStatus;
    }
}
