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
    /** 退避用空实现：断言语义而不是花时间等 1s/2s。 */
    private final AgentInvoker invoker = new AgentInvoker(mapper, mock(CredentialService.class), millis -> { });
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
    @DisplayName("超时在非幂等时只打一次（超时不代表未执行，重试可能重复副作用）")
    void doesNotRetryTimeoutWhenNotIdempotent() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        start(exchange -> {
            calls.incrementAndGet();
            try {
                Thread.sleep(800);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            respond(exchange, 200, "{\"reply\":\"late\"}");
        });

        AgentInvoker.Outcome outcome = invoker.invoke(
                slowProfile(false, 1), mapper.readTree("{\"sessionId\":\"s\",\"user_message\":\"hi\"}"));

        assertThat(outcome.success()).isFalse();
        assertThat(outcome.errorCode()).isEqualTo(AgentInvoker.CODE_TIMEOUT);
        assertThat(outcome.attempts()).hasSize(1);
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("超时在显式声明幂等时按 max_retries 重试")
    void retriesTimeoutWhenIdempotent() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        start(exchange -> {
            calls.incrementAndGet();
            try {
                Thread.sleep(800);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            respond(exchange, 200, "{\"reply\":\"late\"}");
        });

        AgentInvoker.Outcome outcome = invoker.invoke(
                slowProfile(true, 1), mapper.readTree("{\"sessionId\":\"s\",\"user_message\":\"hi\"}"));

        assertThat(outcome.success()).isFalse();
        assertThat(outcome.errorCode()).isEqualTo(AgentInvoker.CODE_TIMEOUT);
        assertThat(outcome.attempts()).hasSize(2);
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("429 按 Retry-After 的秒数退避，不退回指数退避")
    void honorsRetryAfterOnRateLimit() throws Exception {
        List<Long> sleeps = new java.util.ArrayList<>();
        AgentInvoker recording = new AgentInvoker(mapper, mock(CredentialService.class), sleeps::add);
        AtomicInteger calls = new AtomicInteger();
        start(exchange -> {
            calls.incrementAndGet();
            exchange.getResponseHeaders().add("Retry-After", "3");
            respond(exchange, 429, "{\"error\":\"slow down\"}");
        });

        AgentInvoker.Outcome outcome = recording.invoke(
                new AgentInvoker.Profile(endpoint("/invoke"), "POST", mapping(), null, null, null, List.of(),
                        5.0, 2, "v1", false, 0),
                mapper.readTree("{\"sessionId\":\"s\",\"user_message\":\"hi\"}"));

        assertThat(outcome.success()).isFalse();
        assertThat(outcome.errorCode()).isEqualTo(AgentInvoker.CODE_RATE_LIMITED);
        assertThat(calls.get()).isEqualTo(3);
        // 两次重试前都按 Retry-After=3s 等待，而不是 1s、2s。
        assertThat(sleeps).containsExactly(3000L, 3000L);
    }

    @Test
    @DisplayName("429 没有 Retry-After 时退回 min(2^(n-1), 5) 秒退避")
    void fallsBackToExponentialBackoffWithoutRetryAfter() throws Exception {
        List<Long> sleeps = new java.util.ArrayList<>();
        AgentInvoker recording = new AgentInvoker(mapper, mock(CredentialService.class), sleeps::add);
        start(exchange -> respond(exchange, 429, "{\"error\":\"slow down\"}"));

        recording.invoke(
                new AgentInvoker.Profile(endpoint("/invoke"), "POST", mapping(), null, null, null, List.of(),
                        5.0, 2, "v1", false, 0),
                mapper.readTree("{\"sessionId\":\"s\",\"user_message\":\"hi\"}"));

        assertThat(sleeps).containsExactly(1000L, 2000L);
    }

    @Test
    @DisplayName("带执行项上下文时传播 X-Eval-* 与 Idempotency-Key")
    void propagatesRuntimeHeaders() throws Exception {
        AtomicReference<String> idempotency = new AtomicReference<>();
        AtomicReference<String> launchId = new AtomicReference<>();
        AtomicReference<String> datasetItemId = new AtomicReference<>();
        AtomicReference<String> agentVersion = new AtomicReference<>();
        start(exchange -> {
            idempotency.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            launchId.set(exchange.getRequestHeaders().getFirst("X-Eval-Launch-Id"));
            datasetItemId.set(exchange.getRequestHeaders().getFirst("X-Eval-Dataset-Item-Id"));
            agentVersion.set(exchange.getRequestHeaders().getFirst("X-Eval-Agent-Version"));
            respond(exchange, 200, "{\"reply\":\"ok\"}");
        });

        AgentInvoker.Profile profile = new AgentInvoker.Profile(
                endpoint("/invoke"), "POST", mapping(), null, null, null, List.of(), 5.0, 0, "v1", false, 0);
        invoker.invoke(
                profile,
                mapper.readTree("{\"sessionId\":\"s\",\"user_message\":\"hi\"}"),
                new AgentInvoker.ItemContext("launch-1", "item-1", "dsitem-1"));

        assertThat(idempotency.get()).isEqualTo("argus:item-1");
        assertThat(launchId.get()).isEqualTo("launch-1");
        assertThat(datasetItemId.get()).isEqualTo("dsitem-1");
        assertThat(agentVersion.get()).isEqualTo("v1");
    }

    @Test
    @DisplayName("429 的 Retry-After 只认纯数字；HTTP-date 忽略")
    void parsesOnlyNumericRetryAfter() {
        assertThat(AgentInvoker.parseRetryAfterSeconds("2")).isEqualTo(2);
        assertThat(AgentInvoker.parseRetryAfterSeconds(" 7 ")).isEqualTo(7);
        assertThat(AgentInvoker.parseRetryAfterSeconds("Wed, 21 Oct 2015 07:28:00 GMT")).isNull();
        assertThat(AgentInvoker.parseRetryAfterSeconds("")).isNull();
        assertThat(AgentInvoker.parseRetryAfterSeconds(null)).isNull();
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

    @Test
    @DisplayName("不向被测服务发 h2c 升级头（uvicorn 会判成 Unsupported upgrade 并回 422）")
    void doesNotAttemptH2cUpgrade() throws Exception {
        AtomicReference<String> upgrade = new AtomicReference<>();
        AtomicInteger calls = new AtomicInteger();
        start(exchange -> {
            calls.incrementAndGet();
            upgrade.set(exchange.getRequestHeaders().getFirst("Upgrade"));
            // 模拟 uvicorn/h11：收到明文 HTTP/2 升级就拒绝
            if (exchange.getRequestHeaders().getFirst("Upgrade") != null) {
                respond(exchange, 422, "{\"detail\":\"Unsupported upgrade request\"}");
                return;
            }
            respond(exchange, 200, "{\"reply\":\"ok\"}");
        });

        AgentInvoker.Outcome outcome = invoker.invoke(
                profile("/invoke", 0), mapper.readTree("{\"sessionId\":\"s\",\"user_message\":\"hi\"}"));

        assertThat(calls.get()).isEqualTo(1);
        assertThat(upgrade.get()).isNull();
        assertThat(outcome.success()).isTrue();
    }

    // ---- 夹具 ----

    private AgentInvoker.Profile profile(String path, int retries) {
        return new AgentInvoker.Profile(
                endpoint(path), "POST", mapping(), null, null, null, List.of(), 5.0, retries);
    }

    private AgentInvoker.Profile slowProfile(boolean idempotent, int retries) {
        return new AgentInvoker.Profile(
                endpoint("/invoke"), "POST", mapping(), null, null, null, List.of(),
                0.2, retries, "v1", idempotent, 0);
    }

    private String endpoint(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    private static Map<String, String> mapping() {
        return Map.of("sessionId", "input.sessionId", "query", "input.user_message");
    }

    private void start(Handler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // 默认 dispatcher 是单线程：超时重试的第二个请求会排在"慢响应"后面永远打不进来。
        server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(4, runnable -> {
            Thread thread = new Thread(runnable);
            thread.setDaemon(true);
            return thread;
        }));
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
