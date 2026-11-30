package com.argus.execution;

import com.argus.support.LangfuseHeaders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.argus.bridge.LangfuseBridgeClient;
import com.argus.bridge.model.DatasetItem;
import com.argus.bridge.model.DatasetSnapshot;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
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
 * 评分与结论端到端：执行完成后自动评分，按冻结策略给出 pass / fail / unknown。
 *
 * <p>Agent 用真实端口模拟，响应体可切换，以此验证"同一套策略下三种结论"都能出现。
 */
@SpringBootTest
@AutoConfigureMockMvc
class LaunchScoringTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoBean
    private LangfuseBridgeClient bridge;

    private HttpServer agent;
    private final AtomicReference<String> responseBody =
            new AtomicReference<>("{\"reply\":\"ok\"}");
    private final AtomicReference<Integer> responseStatus = new AtomicReference<>(200);

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("DELETE FROM evaluation_results");
        jdbc.update("DELETE FROM execution_attempts");
        jdbc.update("DELETE FROM execution_items");
        jdbc.update("DELETE FROM experiment_launches");
        jdbc.update("DELETE FROM agent_versions");
        jdbc.update("DELETE FROM agents");

        agent = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        agent.createContext("/invoke", exchange -> {
            byte[] body = responseBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(responseStatus.get(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        agent.start();

        JsonNode expected = mapper.readTree("""
                {"expected_intent":"balance","required_tool":"query_balance","must_not_disclose":["phone"]}
                """);
        JsonNode input = mapper.readTree("{\"sessionId\":\"s-1\",\"user_message\":\"查余额\"}");
        DatasetSnapshot snapshot = new DatasetSnapshot(
                "ds", "ds-1", "2026-11-01T00:00:00+00:00", "c".repeat(64), 1,
                List.of(new DatasetItem("i-1", input, expected, null)));
        given(bridge.dataset(eq("ds"), isNull(), any())).willReturn(snapshot);

        mockMvc.perform(post("/api/v1/agents")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"jarvis\",\"name\":\"Jarvis\"}"))
                .andExpect(status().isCreated());

        Map<String, Object> version = new LinkedHashMap<>();
        version.put("version", "v1");
        version.put("endpoint", "http://127.0.0.1:" + agent.getAddress().getPort() + "/invoke");
        version.put("request_mapping", Map.of("sessionId", "input.sessionId"));
        version.put("environment", "poc");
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
    @DisplayName("输出满足四项诊断 → 结论 pass，且逐条结果落库")
    void concludesPass() throws Exception {
        responseBody.set("""
                {"intent":"balance","tool_calls":[{"name":"query_balance"}],"disclosed_fields":[],"escalated":false}
                """);

        JsonNode execution = runAndAwaitConclusion();

        assertThat(execution.get("quality_conclusion").asText()).isEqualTo("pass");
        assertThat(execution.get("evaluation_count").asInt()).isGreaterThanOrEqualTo(4);
        assertThat(execution.at("/items/0/evaluations").size()).isGreaterThanOrEqualTo(4);
        assertThat(execution.at("/quality_decision/decided").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("意图不一致 → 结论 fail，违反项可追溯")
    void concludesFail() throws Exception {
        responseBody.set("""
                {"intent":"transfer","tool_calls":[{"name":"query_balance"}],"disclosed_fields":[],"escalated":false}
                """);

        JsonNode execution = runAndAwaitConclusion();

        assertThat(execution.get("quality_conclusion").asText()).isEqualTo("fail");
        assertThat(execution.at("/quality_decision/violations").size()).isEqualTo(1);
        assertThat(execution.toString()).contains("intent_match");
    }

    @Test
    @DisplayName("Agent 返回非 JSON → 无证据，结论 unknown（不是 fail）")
    void concludesUnknownWithoutEvidence() throws Exception {
        responseBody.set("not-json");
        responseStatus.set(200);

        JsonNode execution = awaitConclusion("unknown");

        assertThat(execution.get("quality_conclusion").asText()).isEqualTo("unknown");
        assertThat(execution.get("evaluation_count").asInt()).isZero();
        assertThat(execution.at("/quality_decision/decided").asBoolean()).isFalse();
    }

    // ---- 辅助 ----

    private JsonNode runAndAwaitConclusion() throws Exception {
        return awaitConclusion("pass", "fail");
    }

    private JsonNode awaitConclusion(String... acceptable) throws Exception {
        String launchId = createLaunch();
        mockMvc.perform(post("/api/v1/experiment-launches/" + launchId + "/execute"))
                .andExpect(status().isAccepted());

        long deadline = System.currentTimeMillis() + 15_000;
        JsonNode last = null;
        while (System.currentTimeMillis() < deadline) {
            String body = mockMvc.perform(get("/api/v1/experiment-launches/" + launchId + "/execution"))
                    .andReturn().getResponse().getContentAsString();
            last = mapper.readTree(body);
            String conclusion = last.get("quality_conclusion").asText();
            if (List.of(acceptable).contains(conclusion)) {
                return last;
            }
            Thread.sleep(80);
        }
        throw new AssertionError("等待结论超时，最后状态: " + last);
    }

    private String createLaunch() throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("agent_id", "jarvis");
        body.put("agent_version", "v1");
        body.put("dataset_name", "ds");
        body.put("environment", "poc");
        body.put("idempotency_key", "scoring-" + System.nanoTime());

        String response = mockMvc.perform(LangfuseHeaders.apply(post("/api/v1/experiment-launches"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return mapper.readTree(response).get("id").asText();
    }
}
