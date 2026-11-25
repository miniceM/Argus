package com.argus.demo;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 测试入口：健康检查 + 一次对话。
 *
 * <p>刻意只有一个对话端点：demo 的价值在于"调用 → trace 上报 → 可回读"闭环，
 * 端口开得越多，越容易把问题归因错地方。
 */
@RestController
@RequestMapping("/demo")
public class ChatController {

    private final ChatService chat;
    private final String otelEndpoint;
    private final String environment;
    private final String release;

    public ChatController(
            ChatService chat,
            @Value("${demo.otel.endpoint}") String otelEndpoint,
            @Value("${demo.env:poc}") String environment,
            @Value("${demo.release:demo-java}") String release) {
        this.chat = chat;
        this.otelEndpoint = otelEndpoint;
        this.environment = environment;
        this.release = release;
    }

    /**
     * 就绪与配置快照。`llm.fake=true` 表示没配 key，返回的是固定话术（trace 仍真实上报）。
     */
    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> otel = new LinkedHashMap<>();
        otel.put("endpoint", otelEndpoint);
        otel.put("service_name", "argus-demo-java");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        body.put("llm", chat.llmStatus());
        body.put("otel", otel);
        body.put("environment", environment);
        body.put("release", release);
        return body;
    }

    /**
     * 一次对话。
     *
     * <p>请求：{@code {"message":"...", "session_id":"可选", "user_id":"可选"}}。
     * 响应带 {@code trace_id}——拿它去 Langfuse 或 Bridge 的 observations 端点就能看到这次调用。
     */
    @PostMapping("/chat")
    public ChatService.ChatResult chat(@RequestBody ChatService.ChatRequest request) {
        return chat.chat(request);
    }

    /** 失败也把 trace_id 带回去：否则调用方只能看到一个 502，没法自证"到底发生了什么"。 */
    @ExceptionHandler(ChatService.ChatException.class)
    public ResponseEntity<Map<String, Object>> onChatFailure(ChatService.ChatException e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", e.getMessage());
        body.put("trace_id", e.traceId());
        return ResponseEntity.status(e.httpStatus()).body(body);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> onBadRequest(IllegalArgumentException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.getMessage()));
    }
}
