package com.argus.launch;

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
 * Launch 冻结端到端。Langfuse 用 mock 代替（A 模块由自己的测试保证契约），
 * 这里只验证"冻结出来的东西对不对"。
 */
@SpringBootTest
@AutoConfigureMockMvc
class LaunchApiTest {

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
        jdbc.update("DELETE FROM experiment_launches");
        jdbc.update("DELETE FROM agent_versions");
        jdbc.update("DELETE FROM agents");
        jdbc.update("DELETE FROM credentials");

        JsonNode input = mapper.readTree("{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        JsonNode expected = mapper.readTree("{\"intent\":\"greet\"}");
        DatasetSnapshot snapshot = new DatasetSnapshot(
                "jarvis-smoke",
                "ds-1",
                "2026-11-01T00:00:00+00:00",
                "a".repeat(64),
                2,
                List.of(
                        new DatasetItem("i-1", input, expected, null),
                        new DatasetItem("i-2", input, expected, null)));
        given(bridge.dataset(eq("jarvis-smoke"), isNull(), any())).willReturn(snapshot);

        mockMvc.perform(post("/api/v1/agents")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"jarvis\",\"name\":\"Jarvis\"}"))
                .andExpect(status().isCreated());

        Map<String, Object> version = new LinkedHashMap<>();
        version.put("version", "v1.0");
        version.put("endpoint", "http://jarvis.local/invoke");
        version.put("request_mapping", Map.of("query", "input.query"));
        version.put("environment", "poc");
        mockMvc.perform(post("/api/v1/agents/jarvis/versions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(version)))
                .andExpect(status().isCreated());
    }

    @Test
    @DisplayName("冻结产出完整四维 Manifest 与三维契约摘要")
    void freezesManifest() throws Exception {
        String body = mockMvc.perform(LangfuseHeaders.apply(post("/api/v1/experiment-launches"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(launchBody("idem-1"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("FROZEN"))
                .andExpect(jsonPath("$.quality_conclusion").value("unknown"))
                .andExpect(jsonPath("$.manifest.schema_version").value("1.2"))
                .andExpect(jsonPath("$.manifest.dataset.snapshot_digest").value("a".repeat(64)))
                .andExpect(jsonPath("$.manifest.dataset.items_count").value(2))
                .andExpect(jsonPath("$.manifest.evaluators.length()").value(4))
                .andExpect(jsonPath("$.manifest.runner.runtime").value("java"))
                .andExpect(jsonPath("$.manifest.runner.build_id").value("test-build-001"))
                .andExpect(jsonPath("$.manifest.agent.spec_digest").isNotEmpty())
                .andExpect(jsonPath("$.manifest.contract_digests.schema_version").value("comparison-contract-1"))
                .andExpect(jsonPath("$.manifest.contract_digests.measurement.digest").isNotEmpty())
                .andExpect(jsonPath("$.manifest.contract_digests.quality_policy.digest").isNotEmpty())
                .andExpect(jsonPath("$.manifest.contract_digests.aggregation_comparison.digest").isNotEmpty())
                .andExpect(jsonPath("$.manifest.execution_policy.max_concurrency").value(4))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode launch = mapper.readTree(body);
        assertThat(launch.get("measurement_digest").asText())
                .isEqualTo(launch.at("/manifest/contract_digests/measurement/digest").asText());
        assertThat(launch.get("quality_policy_digest").asText())
                .isEqualTo(launch.at("/manifest/quality_policy/policy_digest").asText());

        mockMvc.perform(get("/api/v1/experiment-launches/" + launch.get("id").asText()))
                .andExpect(status().isOk())
                // 执行器已实现：内置指标如实标"已验证 + 可作发布证据"
                .andExpect(jsonPath("$.manifest.evaluators[0].contract_status").value("FROZEN_VERIFIED"))
                .andExpect(jsonPath("$.manifest.evaluators[0].release_eligible").value(true));
    }

    @Test
    @DisplayName("同一 idempotency_key 重试返回同一个 Launch")
    void replaysByIdempotencyKey() throws Exception {
        String first = mockMvc.perform(LangfuseHeaders.apply(post("/api/v1/experiment-launches"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(launchBody("same-key"))))
                .andReturn().getResponse().getContentAsString();
        String second = mockMvc.perform(LangfuseHeaders.apply(post("/api/v1/experiment-launches"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(launchBody("same-key"))))
                .andReturn().getResponse().getContentAsString();

        assertThat(mapper.readTree(first).get("id").asText())
                .isEqualTo(mapper.readTree(second).get("id").asText());
        mockMvc.perform(get("/api/v1/experiment-launches"))
                .andExpect(jsonPath("$.count").value(1));
    }

    @Test
    @DisplayName("Launch 环境与 AgentVersion 不一致时拒绝")
    void rejectsEnvironmentMismatch() throws Exception {
        Map<String, Object> body = launchBody("idem-2");
        body.put("environment", "production");

        mockMvc.perform(LangfuseHeaders.apply(post("/api/v1/experiment-launches"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(body)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("ENVIRONMENT_MISMATCH"));
    }

    @Test
    @DisplayName("未知评测指标被拒绝，并提示可用目录")
    void rejectsUnknownEvaluator() throws Exception {
        Map<String, Object> body = launchBody("idem-3");
        body.put("evaluator_ids", List.of("not_a_metric"));

        mockMvc.perform(LangfuseHeaders.apply(post("/api/v1/experiment-launches"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(body)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("EVALUATOR_UNKNOWN"));
    }

    @Test
    @DisplayName("自定义策略可收紧阈值，且只影响 policy digest")
    void customPolicyOnlyChangesPolicyDigest() throws Exception {
        String baseline = mockMvc.perform(LangfuseHeaders.apply(post("/api/v1/experiment-launches"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(launchBody("idem-4"))))
                .andReturn().getResponse().getContentAsString();

        Map<String, Object> body = launchBody("idem-5");
        body.put("quality_policy", Map.of(
                "policy_id", "strict",
                "version", "1.0",
                "rules", List.of(Map.of(
                        "evaluator_id", "intent_match",
                        "operator", ">=",
                        "threshold", 0.95,
                        "required", true))));

        String tightened = mockMvc.perform(LangfuseHeaders.apply(post("/api/v1/experiment-launches"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(body)))
                .andReturn().getResponse().getContentAsString();

        JsonNode base = mapper.readTree(baseline);
        JsonNode strict = mapper.readTree(tightened);
        assertThat(strict.get("quality_policy_digest").asText())
                .isNotEqualTo(base.get("quality_policy_digest").asText());
        assertThat(strict.get("measurement_digest").asText())
                .isEqualTo(base.get("measurement_digest").asText());
    }

    @Test
    @DisplayName("评测指标目录可查，含 definition_digest")
    void listsEvaluatorCatalog() throws Exception {
        mockMvc.perform(get("/api/v1/evaluators"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(9))
                .andExpect(jsonPath("$.evaluators[0].definition_digest").isNotEmpty());
    }

    private Map<String, Object> launchBody(String idempotencyKey) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("agent_id", "jarvis");
        body.put("agent_version", "v1.0");
        body.put("dataset_name", "jarvis-smoke");
        body.put("environment", "poc");
        body.put("idempotency_key", idempotencyKey);
        return body;
    }
}
