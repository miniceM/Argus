package com.argus.execution;

import com.argus.support.LangfuseHeaders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.argus.bridge.LangfuseBridgeClient;
import com.argus.bridge.model.DatasetItem;
import com.argus.bridge.model.DatasetSnapshot;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * 取消恢复（RESUME）与只重评不重调。
 *
 * <p>关掉 worker：这两个能力本身不依赖调度器，关掉才能精确断言"条目被重置/评分被重算"
 * 而不被后台抢占干扰。执行与调度的语义由 ExecutionQueueTest / LaunchScoringTest 覆盖。
 */
@SpringBootTest(properties = "argus.worker.enabled=false")
@AutoConfigureMockMvc
class LaunchLifecycleTest {

    private static final String PASS_OUTPUT = """
            {"intent":"balance","tool_calls":[{"name":"query_balance"}],"disclosed_fields":[],"escalated":false}
            """;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoBean
    private LangfuseBridgeClient bridge;

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("DELETE FROM evaluation_results");
        jdbc.update("DELETE FROM execution_attempts");
        jdbc.update("DELETE FROM execution_items");
        jdbc.update("DELETE FROM experiment_launches");
        jdbc.update("DELETE FROM agent_versions");
        jdbc.update("DELETE FROM agents");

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
        // worker 关闭，endpoint 不会被调用；给一个不可达地址也安全。
        version.put("endpoint", "http://127.0.0.1:9/invoke");
        version.put("request_mapping", Map.of("sessionId", "input.sessionId"));
        version.put("environment", "poc");
        mockMvc.perform(post("/api/v1/agents/jarvis/versions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(version)))
                .andExpect(status().isCreated());
    }

    @Test
    @DisplayName("恢复：cancelled 条目回 pending，succeeded 条目与评分原样保留")
    void resumeRequeuesCancelledItemsAndKeepsSucceeded() throws Exception {
        String launchId = createLaunch();
        setLaunchStatus(launchId, "CANCELLED");
        insertItem("item-1", launchId, "i-1", "succeeded", PASS_OUTPUT);
        insertItem("item-2", launchId, "i-2", "cancelled", null);
        insertScore("ev-1", launchId, "i-1", "intent_match", 1.0);

        mockMvc.perform(post("/api/v1/experiment-launches/" + launchId + "/resume"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.items").value(1));

        assertThat(statusOf(launchId)).isEqualTo("QUEUED");
        assertThat(itemStatus(launchId, "i-1")).isEqualTo("succeeded");
        assertThat(itemStatus(launchId, "i-2")).isEqualTo("pending");
        // 成功条目的评分必须还在：恢复不能把已有证据清掉。
        assertThat(evaluationCount(launchId)).isEqualTo(1);
    }

    @Test
    @DisplayName("恢复：没有任何条目时回到 FROZEN，而不是入队一个空任务")
    void resumeWithoutItemsRestoresFrozen() throws Exception {
        String launchId = createLaunch();
        setLaunchStatus(launchId, "CANCELLED");

        mockMvc.perform(post("/api/v1/experiment-launches/" + launchId + "/resume"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("FROZEN"));

        assertThat(statusOf(launchId)).isEqualTo("FROZEN");
    }

    @Test
    @DisplayName("恢复：非取消状态一律拒绝")
    void resumeRejectsNonCancelled() throws Exception {
        String launchId = createLaunch();
        setLaunchStatus(launchId, "COMPLETED");

        mockMvc.perform(post("/api/v1/experiment-launches/" + launchId + "/resume"))
                .andExpect(status().isConflict());
    }

    @Test
    @DisplayName("重评：用已落库输出重算评分与结论，不调用 Agent")
    void reevaluateRecalculatesFromStoredOutput() throws Exception {
        String launchId = createLaunch();
        setLaunchStatus(launchId, "COMPLETED");
        insertItem("item-1", launchId, "i-1", "succeeded", PASS_OUTPUT);
        // 旧的错误评分：重评后应被 PASS_OUTPUT 覆盖成 1，而不是沿用 0。
        insertScore("ev-1", launchId, "i-1", "intent_match", 0.0);

        mockMvc.perform(post("/api/v1/experiment-launches/" + launchId + "/reevaluate"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.evaluated_items").value(1));

        assertThat(numericScore(launchId, "intent_match")).isEqualTo(1.0);
        assertThat(evaluationCount(launchId)).isGreaterThanOrEqualTo(4);
        assertThat(conclusionOf(launchId)).isEqualTo("pass");
    }

    @Test
    @DisplayName("重评：执行失败的轮次没有输出可评，拒绝")
    void reevaluateRejectsFailedLaunch() throws Exception {
        String launchId = createLaunch();
        setLaunchStatus(launchId, "FAILED");

        mockMvc.perform(post("/api/v1/experiment-launches/" + launchId + "/reevaluate"))
                .andExpect(status().isConflict());
    }

    // ---- 辅助 ----

    private String createLaunch() throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("agent_id", "jarvis");
        body.put("agent_version", "v1");
        body.put("dataset_name", "ds");
        body.put("environment", "poc");
        body.put("idempotency_key", "lifecycle-" + System.nanoTime());

        String response = mockMvc.perform(LangfuseHeaders.apply(post("/api/v1/experiment-launches"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return mapper.readTree(response).get("id").asText();
    }

    private void setLaunchStatus(String launchId, String status) {
        jdbc.update("UPDATE experiment_launches SET status = ? WHERE id = ?", status, launchId);
    }

    private void insertItem(String id, String launchId, String datasetItemId, String status, String outputJson) {
        jdbc.update(
                """
                INSERT INTO execution_items
                  (id, launch_id, dataset_item_id, status, attempt_count, output_json, finished_at)
                VALUES (?, ?, ?, ?, ?, ?, now())
                """,
                id, launchId, datasetItemId, status, 1, outputJson);
    }

    private void insertScore(String id, String launchId, String datasetItemId, String evaluatorId, double value) {
        jdbc.update(
                """
                INSERT INTO evaluation_results
                  (id, launch_id, dataset_item_id, evaluator_id, value_type, numeric_value, created_at)
                VALUES (?, ?, ?, ?, 'NUMERIC', ?, now())
                """,
                id, launchId, datasetItemId, evaluatorId, value);
    }

    private String statusOf(String launchId) {
        return jdbc.queryForObject(
                "SELECT status FROM experiment_launches WHERE id = ?", String.class, launchId);
    }

    private String itemStatus(String launchId, String datasetItemId) {
        return jdbc.queryForObject(
                "SELECT status FROM execution_items WHERE launch_id = ? AND dataset_item_id = ?",
                String.class, launchId, datasetItemId);
    }

    private int evaluationCount(String launchId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(1) FROM evaluation_results WHERE launch_id = ?", Integer.class, launchId);
        return count == null ? 0 : count;
    }

    private Double numericScore(String launchId, String evaluatorId) {
        return jdbc.queryForObject(
                "SELECT numeric_value FROM evaluation_results WHERE launch_id = ? AND evaluator_id = ?",
                Double.class, launchId, evaluatorId);
    }

    private String conclusionOf(String launchId) {
        return jdbc.queryForObject(
                "SELECT quality_conclusion FROM experiment_launches WHERE id = ?", String.class, launchId);
    }
}
