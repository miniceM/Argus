package com.argus.execution;

import com.argus.support.LangfuseHeaders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.argus.bridge.LangfuseBridgeClient;
import com.argus.bridge.model.DatasetItem;
import com.argus.bridge.model.DatasetSnapshot;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 执行编排端到端：真实 HTTP 调用 + 状态迁移 + 取消。
 *
 * <p>用真实端口的假 Agent，而不是 mock 掉 HTTP 客户端——只有这样才能验证
 * `traceparent` 真的到了对端、请求体真的按映射拼出来。
 */
@SpringBootTest
@AutoConfigureMockMvc
class LaunchExecutionTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoBean
    private LangfuseBridgeClient bridge;

    private HttpServer agent;
    private final List<String> receivedTraceparents = new CopyOnWriteArrayList<>();
    /** 假 Agent 的应答状态：默认 200，重跑用例里先置 500 制造失败。 */
    private final java.util.concurrent.atomic.AtomicInteger agentStatus =
            new java.util.concurrent.atomic.AtomicInteger(200);

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("DELETE FROM execution_attempts");
        jdbc.update("DELETE FROM execution_items");
        jdbc.update("DELETE FROM experiment_launches");
        jdbc.update("DELETE FROM agent_versions");
        jdbc.update("DELETE FROM agents");
        jdbc.update("DELETE FROM credentials");

        agent = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        agent.createContext("/invoke", exchange -> {
            receivedTraceparents.add(exchange.getRequestHeaders().getFirst("traceparent"));
            byte[] body = "{\"reply\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(agentStatus.get(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        agent.start();

        JsonNode input = mapper.readTree("{\"sessionId\":\"s-1\",\"user_message\":\"查余额\"}");
        DatasetSnapshot snapshot = new DatasetSnapshot(
                "jarvis-smoke", "ds-1", "2026-11-01T00:00:00+00:00", "a".repeat(64), 2,
                List.of(
                        new DatasetItem("i-1", input, mapper.readTree("{}"), null),
                        new DatasetItem("i-2", input, mapper.readTree("{}"), null)));
        given(bridge.dataset(eq("jarvis-smoke"), isNull(), any())).willReturn(snapshot);

        mockMvc.perform(post("/api/v1/agents")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"jarvis\",\"name\":\"Jarvis\"}"))
                .andExpect(status().isCreated());

        Map<String, Object> version = new LinkedHashMap<>();
        version.put("version", "v1.0");
        version.put("endpoint", "http://127.0.0.1:" + agent.getAddress().getPort() + "/invoke");
        version.put("request_mapping", Map.of(
                "sessionId", "input.sessionId",
                "query", "input.user_message"));
        version.put("environment", "poc");
        version.put("timeout_seconds", 5.0);
        version.put("max_retries", 1);
        mockMvc.perform(post("/api/v1/agents/jarvis/versions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(version)))
                .andExpect(status().isCreated());
    }

    @AfterEach
    void tearDown() {
        if (agent != null) {
            agent.stop(0);
        }
    }

    @Test
    @DisplayName("执行两条用例：逐条成功、Attempt 留痕、traceparent 送达")
    void executesAllItems() throws Exception {
        String launchId = createLaunch("exec-1");

        mockMvc.perform(post("/api/v1/experiment-launches/" + launchId + "/execute"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items").value(2));

        JsonNode execution = awaitTerminal(launchId, "COMPLETED");
        assertThat(execution.get("succeeded").asInt()).isEqualTo(2);
        assertThat(execution.get("failed").asInt()).isZero();
        assertThat(execution.at("/items/0/output/reply").asText()).isEqualTo("ok");
        assertThat(execution.at("/items/0/attempts").asInt()).isGreaterThanOrEqualTo(1);

        assertThat(receivedTraceparents).hasSize(2);
        assertThat(receivedTraceparents).allSatisfy(value ->
                assertThat(value).matches("00-[0-9a-f]{32}-[0-9a-f]{16}-01"));
    }

    @Test
    @DisplayName("重复执行被拒绝，避免同一 Launch 跑两遍")
    void rejectsSecondExecute() throws Exception {
        String launchId = createLaunch("exec-2");
        mockMvc.perform(post("/api/v1/experiment-launches/" + launchId + "/execute"))
                .andExpect(status().isAccepted());
        awaitTerminal(launchId, "COMPLETED");

        mockMvc.perform(post("/api/v1/experiment-launches/" + launchId + "/execute"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("LAUNCH_NOT_EXECUTABLE"));
    }

    @Test
    @DisplayName("FROZEN 状态取消直接进入 CANCELLED，且之后不可执行")
    void cancelsBeforeExecution() throws Exception {
        String launchId = createLaunch("exec-3");

        mockMvc.perform(post("/api/v1/experiment-launches/" + launchId + "/cancel"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        mockMvc.perform(post("/api/v1/experiment-launches/" + launchId + "/execute"))
                .andExpect(status().isConflict());
    }

    @Test
    @DisplayName("执行详情可查，初始状态包含全部条目")
    void reportsExecutionStatus() throws Exception {
        String launchId = createLaunch("exec-4");
        mockMvc.perform(post("/api/v1/experiment-launches/" + launchId + "/execute"))
                .andExpect(status().isAccepted());

        awaitTerminal(launchId, "COMPLETED");
        mockMvc.perform(get("/api/v1/experiment-launches/" + launchId + "/execution"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2));
    }

    @Test
    @DisplayName("重跑失败项：成功条目保留、尝试记录重来、终态可再次入队")
    void retriesFailedItemsOnly() throws Exception {
        agentStatus.set(500);
        String launchId = createLaunch("exec-retry");
        mockMvc.perform(post("/api/v1/experiment-launches/" + launchId + "/execute"))
                .andExpect(status().isAccepted());

        JsonNode failed = awaitTerminal(launchId, "FAILED");
        assertThat(failed.get("failed").asInt()).isEqualTo(2);

        agentStatus.set(200);
        mockMvc.perform(post("/api/v1/experiment-launches/" + launchId + "/retry-failed"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.items").value(2));

        JsonNode done = awaitTerminal(launchId, "COMPLETED");
        assertThat(done.get("succeeded").asInt()).isEqualTo(2);
        assertThat(done.get("failed").asInt()).isZero();
        // 尝试次数从 0 重新计：上一轮的 2 次（1 次原始 + 1 次重试）不能带进来。
        assertThat(done.at("/items/0/attempts").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("没有失败项时拒绝重跑，避免空转入队")
    void rejectsRetryWithoutFailedItems() throws Exception {
        String launchId = createLaunch("exec-retry-none");
        mockMvc.perform(post("/api/v1/experiment-launches/" + launchId + "/execute"))
                .andExpect(status().isAccepted());
        awaitTerminal(launchId, "COMPLETED");

        mockMvc.perform(post("/api/v1/experiment-launches/" + launchId + "/retry-failed"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("NO_FAILED_ITEMS"));
    }

    // ---- 辅助 ----

    private String createLaunch(String idempotencyKey) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("agent_id", "jarvis");
        body.put("agent_version", "v1.0");
        body.put("dataset_name", "jarvis-smoke");
        body.put("environment", "poc");
        body.put("idempotency_key", idempotencyKey);

        String response = mockMvc.perform(LangfuseHeaders.apply(post("/api/v1/experiment-launches"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString();
        return mapper.readTree(response).get("id").asText();
    }

    private JsonNode awaitTerminal(String launchId, String expected) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000;
        JsonNode last = null;
        while (System.currentTimeMillis() < deadline) {
            String body = mockMvc.perform(get("/api/v1/experiment-launches/" + launchId + "/execution"))
                    .andReturn().getResponse().getContentAsString();
            last = mapper.readTree(body);
            String status = last.get("status").asText();
            if (expected.equals(status)) {
                return last;
            }
            if (List.of("FAILED", "PARTIAL_FAILED", "CANCELLED", "COMPLETED").contains(status)) {
                throw new AssertionError("期望 " + expected + "，实际 " + status + "：" + body);
            }
            Thread.sleep(50);
        }
        throw new AssertionError("等待执行超时，最后状态: " + last);
    }
}
