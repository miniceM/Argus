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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
 * P4-b-2 证据链：不可变快照修订 + 发布门禁（fail-closed）。
 *
 * <p>关掉 worker：这里只验证"证据怎么存、门禁怎么判"，不涉及调度。
 * 直接落库构造执行结果，是为了精确控制"通过/回归/不可比"三种输入。
 */
@SpringBootTest(properties = "argus.worker.enabled=false")
@AutoConfigureMockMvc
class EvidenceChainTest {

    private static final String DIGEST = "c".repeat(64);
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
        jdbc.update("DELETE FROM release_gates");
        jdbc.update("DELETE FROM dataset_snapshots");
        jdbc.update("DELETE FROM agent_baselines");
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
                "ds", "ds-1", "2026-11-01T00:00:00+00:00", DIGEST, 1,
                List.of(new DatasetItem("i-1", input, expected, null)));
        given(bridge.dataset(eq("ds"), isNull(), any())).willReturn(snapshot);

        mockMvc.perform(post("/api/v1/agents")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"jarvis\",\"name\":\"Jarvis\"}"))
                .andExpect(status().isCreated());

        Map<String, Object> version = new LinkedHashMap<>();
        version.put("version", "v1");
        version.put("endpoint", "http://127.0.0.1:9/invoke");
        version.put("request_mapping", Map.of("sessionId", "input.sessionId"));
        version.put("environment", "poc");
        mockMvc.perform(post("/api/v1/agents/jarvis/versions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(version)))
                .andExpect(status().isCreated());
    }

    @Test
    @DisplayName("快照修订：同一 digest 只登记一次，且能按 digest 读回内容")
    void recordsSnapshotOncePerDigest() throws Exception {
        createLaunch("chain-a");
        createLaunch("chain-b");

        assertThat(jdbc.queryForObject("SELECT COUNT(1) FROM dataset_snapshots", Integer.class))
                .isEqualTo(1);

        mockMvc.perform(get("/api/v1/dataset-snapshots/" + DIGEST))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.snapshot_digest").value(DIGEST))
                .andExpect(jsonPath("$.item_count").value(1))
                .andExpect(jsonPath("$.dataset_name").value("ds"));
    }

    @Test
    @DisplayName("门禁：无回归且结论 pass → PASSED")
    void gatePassesWithoutRegression() throws Exception {
        String baseline = createLaunch("gate-pass-base");
        String candidate = createLaunch("gate-pass-cand");
        seed(baseline, "COMPLETED", "pass", 1.0);
        seed(candidate, "COMPLETED", "pass", 1.0);
        setBaseline(baseline);

        JsonNode gate = gate(candidate, null);

        assertThat(gate.get("decision").asText()).isEqualTo("PASSED");
        assertThat(gate.get("reasons")).isEmpty();
        assertThat(gate.get("baseline_launch_id").asText()).isEqualTo(baseline);
    }

    @Test
    @DisplayName("门禁：候选轮质量 fail 且有回归 → BLOCKED，理由全列出")
    void gateBlocksOnRegression() throws Exception {
        String baseline = createLaunch("gate-reg-base");
        String candidate = createLaunch("gate-reg-cand");
        seed(baseline, "COMPLETED", "pass", 1.0);
        seed(candidate, "COMPLETED", "fail", 0.0);
        setBaseline(baseline);

        JsonNode gate = gate(candidate, null);
        String reasons = gate.get("reasons").toString();

        assertThat(gate.get("decision").asText()).isEqualTo("BLOCKED");
        assertThat(reasons).contains("QUALITY_FAIL");
        assertThat(reasons).contains("REGRESSED");
    }

    @Test
    @DisplayName("门禁：没有基线 → BLOCKED（不能因为没基线就默认放行）")
    void gateBlocksWithoutBaseline() throws Exception {
        String candidate = createLaunch("gate-nobase");
        seed(candidate, "COMPLETED", "pass", 1.0);

        JsonNode gate = gate(candidate, null);

        assertThat(gate.get("decision").asText()).isEqualTo("BLOCKED");
        assertThat(gate.get("reasons").toString()).contains("NO_BASELINE");
    }

    @Test
    @DisplayName("门禁：环境不同 → BLOCKED / NOT_COMPARABLE")
    void gateBlocksWhenIncomparable() throws Exception {
        String baseline = createLaunch("gate-inc-base");
        String candidate = createLaunch("gate-inc-cand");
        seed(baseline, "COMPLETED", "pass", 1.0);
        seed(candidate, "COMPLETED", "pass", 1.0);
        // 直接改环境列，模拟"跨环境拿来做门禁"这种错误用法
        jdbc.update("UPDATE experiment_launches SET environment = 'prod' WHERE id = ?", candidate);

        JsonNode gate = gate(candidate, baseline);

        assertThat(gate.get("decision").asText()).isEqualTo("BLOCKED");
        assertThat(gate.get("reasons").toString()).contains("NOT_COMPARABLE");
    }

    @Test
    @DisplayName("门禁判定可回读（审计需要）")
    void gateIsRetrievable() throws Exception {
        String candidate = createLaunch("gate-read");
        seed(candidate, "COMPLETED", "pass", 1.0);

        JsonNode gate = gate(candidate, null);
        mockMvc.perform(get("/api/v1/release-gates/" + gate.get("gate_id").asText()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("BLOCKED"))
                .andExpect(jsonPath("$.candidate_launch_id").value(candidate));
    }

    // ---- 辅助 ----

    private String createLaunch(String idempotencyKey) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("agent_id", "jarvis");
        body.put("agent_version", "v1");
        body.put("dataset_name", "ds");
        body.put("environment", "poc");
        body.put("idempotency_key", idempotencyKey);
        // 只留一个规则，便于用一条评分精确构造 pass / fail
        body.put("quality_policy", Map.of(
                "rules", List.of(Map.of(
                        "evaluator_id", "intent_match",
                        "operator", ">=",
                        "threshold", 1.0))));

        String response = mockMvc.perform(LangfuseHeaders.apply(post("/api/v1/experiment-launches"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return mapper.readTree(response).get("id").asText();
    }

    private void seed(String launchId, String status, String quality, double intentMatch) {
        jdbc.update(
                "UPDATE experiment_launches SET status = ?, quality_conclusion = ? WHERE id = ?",
                status, quality, launchId);
        jdbc.update(
                """
                INSERT INTO execution_items
                  (id, launch_id, dataset_item_id, status, attempt_count, output_json, finished_at)
                VALUES (?, ?, ?, 'succeeded', 1, ?, now())
                """,
                UUID.randomUUID().toString(), launchId, "i-1", PASS_OUTPUT);
        jdbc.update(
                """
                INSERT INTO evaluation_results
                  (id, launch_id, dataset_item_id, evaluator_id, value_type, numeric_value, created_at)
                VALUES (?, ?, ?, 'intent_match', 'NUMERIC', ?, now())
                """,
                UUID.randomUUID().toString(), launchId, "i-1", intentMatch);
    }

    private void setBaseline(String launchId) {
        jdbc.update(
                """
                INSERT INTO agent_baselines (agent_id, environment, launch_id, updated_at)
                VALUES ('jarvis', 'poc', ?, now())
                """,
                launchId);
    }

    private JsonNode gate(String candidateId, String baselineId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("candidate_launch_id", candidateId);
        if (baselineId != null) {
            body.put("baseline_launch_id", baselineId);
        }
        String response = mockMvc.perform(post("/api/v1/release-gates")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return mapper.readTree(response);
    }
}
