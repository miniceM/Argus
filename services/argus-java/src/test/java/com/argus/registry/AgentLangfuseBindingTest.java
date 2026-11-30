package com.argus.registry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
 * Agent 级 Langfuse 绑定：#255 语义——一个 Agent 配一次，所有版本与轮次共享；
 * 每轮 Launch 只保留冻结路由，换绑不影响历史。
 *
 * <p>Bridge 被 mock：这里验证的是 B 侧"绑在哪、怎么复用、怎么不泄漏密钥"。
 */
@SpringBootTest
@AutoConfigureMockMvc
class AgentLangfuseBindingTest {

    private static final String BINDING_A =
            "{\"base_url\":\"https://lf-a.example\",\"public_key\":\"pk-a\",\"secret_key\":\"sk-a\",\"project_id\":\"proj-a\"}";
    private static final String BINDING_B =
            "{\"base_url\":\"https://lf-b.example\",\"public_key\":\"pk-b\",\"secret_key\":\"sk-b\",\"project_id\":\"proj-b\"}";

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

        DatasetSnapshot snapshot = new DatasetSnapshot(
                "jarvis-smoke",
                "ds-1",
                "2026-11-01T00:00:00+00:00",
                "a".repeat(64),
                1,
                List.of(new DatasetItem("i-1", mapper.readTree("{\"query\":\"hi\"}"), null, null)));
        given(bridge.dataset(any(), any(), any())).willReturn(snapshot);
    }

    @Test
    @DisplayName("注册 Agent 时绑定 Langfuse：响应只回显标识，不含任何密钥")
    void createsAgentWithBinding() throws Exception {
        String body = "{\"id\":\"jarvis\",\"name\":\"Jarvis\",\"langfuse\":" + BINDING_A + "}";

        String response = mockMvc.perform(post("/api/v1/agents")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.langfuse_bound").value(true))
                .andExpect(jsonPath("$.langfuse_base_url").value("https://lf-a.example"))
                .andExpect(jsonPath("$.langfuse_project_id").value("proj-a"))
                .andReturn().getResponse().getContentAsString();

        assertThat(response).doesNotContain("sk-a").doesNotContain("pk-a").doesNotContain("ciphertext");
    }

    @Test
    @DisplayName("未绑定的 Agent 不能发起评测；带上兜底头则允许，并标记来源")
    void rejectsLaunchWhenAgentUnbound() throws Exception {
        createAgentWithoutBinding("jarvis");
        createVersion();

        mockMvc.perform(post("/api/v1/experiment-launches")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(launchBody("k-1"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("AGENT_LANGFUSE_NOT_BOUND"));

        // 兜底：脚本/调试可以直接给头，不需要先改 Agent
        mockMvc.perform(post("/api/v1/experiment-launches")
                        .header("X-Langfuse-Base-Url", "https://lf-header.example")
                        .header("X-Langfuse-Public-Key", "pk-h")
                        .header("X-Langfuse-Secret-Key", "sk-h")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(launchBody("k-2"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.manifest.langfuse_connection.source").value("REQUEST_SCOPED"));
    }

    @Test
    @DisplayName("评测复用 Agent 绑定：不带任何凭据头也能冻结，Manifest 标记 BOUND")
    void launchUsesAgentBinding() throws Exception {
        createAgentWithBinding("jarvis", BINDING_A);
        createVersion();

        mockMvc.perform(post("/api/v1/experiment-launches")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(launchBody("k-3"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.manifest.langfuse_connection.source").value("BOUND"))
                .andExpect(jsonPath("$.manifest.langfuse_connection.base_url").value("https://lf-a.example"))
                .andExpect(jsonPath("$.manifest.langfuse_connection.project_id").value("proj-a"));
    }

    @Test
    @DisplayName("换绑只影响之后新发起的评测，历史 Manifest 保持不变")
    void rebindingAffectsFutureLaunchesOnly() throws Exception {
        createAgentWithBinding("jarvis", BINDING_A);
        createVersion();

        String first = mockMvc.perform(post("/api/v1/experiment-launches")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(launchBody("k-4"))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        JsonNode frozen = mapper.readTree(first).get("manifest");

        mockMvc.perform(put("/api/v1/agents/jarvis/langfuse")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BINDING_B))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.langfuse_project_id").value("proj-b"));

        String second = mockMvc.perform(post("/api/v1/experiment-launches")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(launchBody("k-5"))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        assertThat(mapper.readTree(second).at("/manifest/langfuse_connection/project_id").asText())
                .isEqualTo("proj-b");

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/experiment-launches/" + mapper.readTree(first).get("id").asText()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.manifest.langfuse_connection.project_id").value("proj-a"));
        // 老轮次的冻结内容逐字段与当时一致
        assertThat(mapper.readTree(first).get("manifest")).isEqualTo(frozen);
    }

    @Test
    @DisplayName("解绑后无法发起新评测")
    void unbindBlocksNewLaunches() throws Exception {
        createAgentWithBinding("jarvis", BINDING_A);
        createVersion();

        mockMvc.perform(delete("/api/v1/agents/jarvis/langfuse"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.langfuse_bound").value(false));

        mockMvc.perform(post("/api/v1/experiment-launches")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(launchBody("k-6"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("AGENT_LANGFUSE_NOT_BOUND"));
    }

    private void createAgentWithoutBinding(String id) throws Exception {
        mockMvc.perform(post("/api/v1/agents")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"" + id + "\",\"name\":\"Jarvis\"}"))
                .andExpect(status().isCreated());
    }

    private void createAgentWithBinding(String id, String binding) throws Exception {
        mockMvc.perform(post("/api/v1/agents")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"" + id + "\",\"name\":\"Jarvis\",\"langfuse\":" + binding + "}"))
                .andExpect(status().isCreated());
    }

    private void createVersion() throws Exception {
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
