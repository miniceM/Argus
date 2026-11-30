package com.argus.execution;

import com.argus.support.LangfuseHeaders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.argus.bridge.LangfuseBridgeClient;
import com.argus.bridge.model.DatasetItem;
import com.argus.bridge.model.DatasetSnapshot;
import com.argus.bridge.model.ScoreList;
import com.argus.bridge.model.ScoreRow;
import com.fasterxml.jackson.core.type.TypeReference;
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
 * 托管评分采纳：Argus 不执行，只从 Langfuse 读 EVAL Score 并校验后落库。
 *
 * <p>三条底线：rule_id 不匹配不采纳（防串）、类型不符不硬转（缺证据就是缺证据）、
 * 采纳后要真正参与判定。
 */
@SpringBootTest(properties = "argus.worker.enabled=false")
@AutoConfigureMockMvc
class ManagedScoreTest {

    private static final String TRACE = "a".repeat(32);
    private static final String SCORE_NAME = "hallucination";
    private static final String RULE_ID = "rule-42";
    private static final String EVALUATOR_ID = "langfuse_hallucination";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private LaunchScoringService scoring;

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
        version.put("endpoint", "http://127.0.0.1:9/invoke");
        version.put("request_mapping", Map.of("sessionId", "input.sessionId"));
        version.put("environment", "poc");
        mockMvc.perform(post("/api/v1/agents/jarvis/versions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(version)))
                .andExpect(status().isCreated());
    }

    @Test
    @DisplayName("采纳：rule_id 匹配则落库，并真正参与质量判定")
    void adoptsManagedScoreWhenRuleMatches() throws Exception {
        String launchId = createLaunch();
        seedSucceededItem(launchId);
        given(bridge.scores(eq(TRACE), isNull(), eq(SCORE_NAME), eq("EVAL"), eq(50), any()))
                .willReturn(new ScoreList(1, List.of(score(1.0, RULE_ID))));

        scoring.finalizeLaunch(launchId, manifestOf(launchId));

        assertThat(numericScore(launchId)).isEqualTo(1.0);
        assertThat(conclusionOf(launchId)).isEqualTo("pass");
    }

    @Test
    @DisplayName("防串：rule_id 不匹配的分数不采纳")
    void skipsWhenRuleMismatch() throws Exception {
        String launchId = createLaunch();
        seedSucceededItem(launchId);
        given(bridge.scores(eq(TRACE), isNull(), eq(SCORE_NAME), eq("EVAL"), eq(50), any()))
                .willReturn(new ScoreList(1, List.of(score(1.0, "other-rule"))));

        scoring.finalizeLaunch(launchId, manifestOf(launchId));

        assertThat(evaluationCount(launchId)).isZero();
        assertThat(conclusionOf(launchId)).isEqualTo("unknown");
    }

    @Test
    @DisplayName("类型不符：不硬转成数字，留作缺证据")
    void skipsWhenTypeMismatch() throws Exception {
        String launchId = createLaunch();
        seedSucceededItem(launchId);
        given(bridge.scores(eq(TRACE), isNull(), eq(SCORE_NAME), eq("EVAL"), eq(50), any()))
                .willReturn(new ScoreList(1, List.of(score("not-a-number", RULE_ID))));

        scoring.finalizeLaunch(launchId, manifestOf(launchId));

        assertThat(evaluationCount(launchId)).isZero();
        assertThat(conclusionOf(launchId)).isEqualTo("unknown");
    }

    // ---- 辅助 ----

    private ScoreRow score(Object value, String ruleId) {
        return new ScoreRow("s-1", SCORE_NAME, "NUMERIC", value, "EVAL", TRACE, null, "ok",
                ruleId, "eval-1", null);
    }

    private String createLaunch() throws Exception {
        Map<String, Object> managed = new LinkedHashMap<>();
        managed.put("evaluator_id", EVALUATOR_ID);
        managed.put("score_name", SCORE_NAME);
        managed.put("rule_id", RULE_ID);
        managed.put("result_type", "numeric");
        managed.put("threshold", 0.5);
        managed.put("direction", "higher_is_better");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("agent_id", "jarvis");
        body.put("agent_version", "v1");
        body.put("dataset_name", "ds");
        body.put("environment", "poc");
        body.put("idempotency_key", "managed-" + System.nanoTime());
        body.put("evaluator_ids", List.of("intent_match"));
        body.put("managed_scores", List.of(managed));
        // 只让托管评分参与判定，便于精确断言"采纳与否"
        body.put("quality_policy", Map.of("rules", List.of(Map.of(
                "evaluator_id", EVALUATOR_ID, "operator", ">=", "threshold", 0.5))));

        String response = mockMvc.perform(LangfuseHeaders.apply(post("/api/v1/experiment-launches"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return mapper.readTree(response).get("id").asText();
    }

    private void seedSucceededItem(String launchId) {
        jdbc.update("UPDATE experiment_launches SET status = 'COMPLETED' WHERE id = ?", launchId);
        jdbc.update(
                """
                INSERT INTO execution_items
                  (id, launch_id, dataset_item_id, status, attempt_count, output_json, trace_id, finished_at)
                VALUES (?, ?, 'i-1', 'succeeded', 1, '{"reply":"ok"}', ?, now())
                """,
                UUID.randomUUID().toString(), launchId, TRACE);
    }

    private Map<String, Object> manifestOf(String launchId) throws Exception {
        String json = jdbc.queryForObject(
                "SELECT manifest_json FROM experiment_launches WHERE id = ?", String.class, launchId);
        return mapper.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {
        });
    }

    private Double numericScore(String launchId) {
        return jdbc.queryForObject(
                "SELECT numeric_value FROM evaluation_results WHERE launch_id = ? AND evaluator_id = ?",
                Double.class, launchId, EVALUATOR_ID);
    }

    private int evaluationCount(String launchId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(1) FROM evaluation_results WHERE launch_id = ?", Integer.class, launchId);
        return count == null ? 0 : count;
    }

    private String conclusionOf(String launchId) {
        return jdbc.queryForObject(
                "SELECT quality_conclusion FROM experiment_launches WHERE id = ?", String.class, launchId);
    }
}
