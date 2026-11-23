package com.argus.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.argus.credentials.CredentialService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 调用语义测试：钉住 traceparent、请求映射、错误分类与重试边界。
 * 用 JDK 自带 HttpServer 起真实端口，避免"mock 了 HTTP 却测不到真实行为"。
 */
class AgentInvokerTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final AgentInvoker invoker = new AgentInvoker(mapper, mock(CredentialService.class));
    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("按 request_mapping 组装 body，并传播 W3C traceparent")
    void mapsRequestAndPropagatesTraceparent() throws Exception {
        AtomicReference<String> receivedTraceparent = new AtomicReference<>();
        AtomicReference<String> receivedBody = new AtomicReference<>();
        start(exchange -> {
            receivedTraceparent.set(exchange.getRequestHeaders().getFirst("traceparent"));
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{\"reply\":\"ok\",\"tokens\":5}");
        });

        JsonNode input = mapper.readTree("{\"sessionId\":\"s-1\",\"user_message\":\"查余额\"}");
        AgentInvoker.Outcome outcome = invoker.invoke(profile("/invoke", 0), input);

        assertThat(outcome.success()).isTrue();
        assertThat(outcome.output()).containsEntry("reply", "ok");
        assertThat(outcome.traceId()).matches("[0-9a-f]{32}");
        assertThat(receivedTraceparent.get()).matches("00-[0-9a-f]{32}-[0-9a-f]{16}-01");
        assertThat(receivedBody.get()).contains("\"query\":\"查余额\"").contains("\"sessionId\":\"s-1\"");
    }

    @Test
    @DisplayName("202 视为 INVALID_RESPONSE 且不重试")
    void rejectsAsyncResponseWithoutRetry() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        start(exchange -> {
            calls.incrementAndGet();
            respond(exchange, 202, "{\"status\":\"accepted\"}");
        });

        AgentInvoker.Outcome outcome = invoker.invoke(profile("/invoke", 2), mapper.readTree("{\"sessionId\":\"s\",\"user_message\":\"hi\"}"));

        assertThat(outcome.success()).isFalse();
        assertThat(outcome.errorCode()).isEqualTo(AgentInvoker.CODE_INVALID_RESPONSE);
        assertThat(calls.get()).isEqualTo(1);
        assertThat(outcome.attempts()).hasSize(1);
    }

    @Test
    @DisplayName("5xx 按 max_retries 重试，成功时 Attempt 逐次留痕")
    void retriesOnServerError() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        start(exchange -> {
            int call = calls.incrementAndGet();
            if (call < 3) {
                respond(exchange, 500, "{\"error\":\"boom\"}");
            } else {
                respond(exchange, 200, "{\"reply\":\"ok\"}");
            }
        });

        AgentInvoker.Outcome outcome = invoker.invoke(profile("/invoke", 2), mapper.readTree("{\"sessionId\":\"s\",\"user_message\":\"hi\"}"));

        assertThat(outcome.success()).isTrue();
        assertThat(outcome.attempts()).hasSize(3);
        assertThat(outcome.attempts()).extracting(AgentInvoker.AttemptOutcome::status)
                .containsExactly("failed", "failed", "succeeded");
    }

    @Test
    @DisplayName("4xx（非 429）不重试，直接失败")
    void doesNotRetryClientError() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        start(exchange -> {
            calls.incrementAndGet();
            respond(exchange, 400, "{\"error\":\"bad\"}");
        });

        AgentInvoker.Outcome outcome = invoker.invoke(profile("/invoke", 3), mapper.readTree("{\"sessionId\":\"s\",\"user_message\":\"hi\"}"));

        assertThat(outcome.success()).isFalse();
        assertThat(outcome.errorCode()).isEqualTo(AgentInvoker.CODE_HTTP_ERROR);
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("超时归类为 TIMEOUT，并按重试次数累加 Attempt")
    void timesOutAndRetries() throws Exception {
        start(exchange -> {
            try {
                Thread.sleep(800);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            respond(exchange, 200, "{\"reply\":\"late\"}");
        });

        AgentInvoker.Profile slow = new AgentInvoker.Profile(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/invoke",
                "POST",
                Map.of("sessionId", "input.sessionId", "query", "input.user_message"),
                null,
                null,
                null,
                List.of(),
                0.2,
                1);

        AgentInvoker.Outcome outcome = invoker.invoke(slow, mapper.readTree("{\"sessionId\":\"s\",\"user_message\":\"hi\"}"));

        assertThat(outcome.success()).isFalse();
        assertThat(outcome.errorCode()).isEqualTo(AgentInvoker.CODE_TIMEOUT);
        assertThat(outcome.attempts()).hasSize(2);
    }

    @Test
    @DisplayName("response_mapping 取不到非空文本时拒绝")
    void rejectsMissingAnswerPath() throws Exception {
        start(exchange -> respond(exchange, 200, "{\"data\":{\"text\":\"\"}}"));

        AgentInvoker.Profile mapped = new AgentInvoker.Profile(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/invoke",
                "POST",
                Map.of("sessionId", "input.sessionId", "query", "input.user_message"),
                Map.of("answer_path", "data.text"),
                null,
                null,
                List.of(),
                5.0,
                0);

        AgentInvoker.Outcome outcome = invoker.invoke(mapped, mapper.readTree("{\"sessionId\":\"s\",\"user_message\":\"hi\"}"));

        assertThat(outcome.success()).isFalse();
        assertThat(outcome.errorCode()).isEqualTo(AgentInvoker.CODE_INVALID_RESPONSE);
    }

    @Test
    @DisplayName("映射路径不存在时归类为 REQUEST_BUILD_FAILED，不发起调用")
    void failsFastOnMissingMapping() throws Exception {
        AgentInvoker.Outcome outcome = invoker.invoke(new AgentInvoker.Profile("http://127.0.0.1:1/invoke", "POST",
                        Map.of("sessionId", "input.sessionId", "query", "input.user_message"),
                        null, null, null, List.of(), 1.0, 0),
                mapper.readTree("{\"other\":1}"));

        assertThat(outcome.success()).isFalse();
        assertThat(outcome.errorCode()).isEqualTo(AgentInvoker.CODE_REQUEST_BUILD);
        assertThat(outcome.attempts()).isEmpty();
    }

    // ---- 夹具 ----

    private AgentInvoker.Profile profile(String path, int retries) {
        return new AgentInvoker.Profile(
                "http://127.0.0.1:" + server.getAddress().getPort() + path,
                "POST",
                Map.of("sessionId", "input.sessionId", "query", "input.user_message"),
                null,
                null,
                null,
                List.of(),
                5.0,
                retries);
    }

    private void start(Handler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/invoke", exchange -> handler.handle(exchange));
        server.start();
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private interface Handler {
        void handle(com.sun.net.httpserver.HttpExchange exchange) throws IOException;
    }
}
