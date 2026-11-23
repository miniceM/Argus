package com.argus.registry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.test.web.servlet.MockMvc;

/** Registry 端到端（H2 + schema.sql）：注册、幂等重放、版本冲突与校验拒绝。 */
@SpringBootTest
@AutoConfigureMockMvc
class RegistryApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM agent_versions");
        jdbc.update("DELETE FROM agents");
        jdbc.update("DELETE FROM credentials");
    }

    @Test
    @DisplayName("注册 Agent 时由名称推导 id")
    void createsAgentFromName() throws Exception {
        mockMvc.perform(post("/api/v1/agents")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Jarvis 客服\",\"description\":\"AG-UI 网关\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("jarvis"))
                .andExpect(jsonPath("$.status").value("active"))
                .andExpect(jsonPath("$.version_count").value(0));
    }

    @Test
    @DisplayName("重复注册同一 Agent 返回 409")
    void rejectsDuplicateAgent() throws Exception {
        createAgent("jarvis");
        mockMvc.perform(post("/api/v1/agents")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"jarvis\",\"name\":\"Jarvis\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("AGENT_EXISTS"));
    }

    @Test
    @DisplayName("注册版本返回与 Python 完全一致的 spec_digest")
    void createsVersionWithPythonParityDigest() throws Exception {
        createAgent("jarvis");

        String body = mapper.writeValueAsString(versionBody("v1", "http://demo-agent-v1:8080/invoke"));
        mockMvc.perform(post("/api/v1/agents/jarvis/versions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.spec_digest")
                        .value("2feabe9d446ea406d203545f3947d84fe004a7e2824ea81172ab59e906813c3c"))
                .andExpect(jsonPath("$.environment").value("poc"));
    }

    @Test
    @DisplayName("同版本同规格重复提交幂等，不新增记录")
    void replaysIdempotently() throws Exception {
        createAgent("jarvis");
        String body = mapper.writeValueAsString(versionBody("v1", "http://demo-agent-v1:8080/invoke"));

        String first = mockMvc.perform(post("/api/v1/agents/jarvis/versions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn()
                .getResponse()
                .getContentAsString();
        String second = mockMvc.perform(post("/api/v1/agents/jarvis/versions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn()
                .getResponse()
                .getContentAsString();

        assertThat(mapper.readTree(first).get("id").asText())
                .isEqualTo(mapper.readTree(second).get("id").asText());
        mockMvc.perform(get("/api/v1/agents/jarvis/versions"))
                .andExpect(jsonPath("$.count").value(1));
    }

    @Test
    @DisplayName("同版本不同规格被拒绝，历史不可覆盖")
    void rejectsVersionOverwrite() throws Exception {
        createAgent("jarvis");
        mockMvc.perform(post("/api/v1/agents/jarvis/versions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(versionBody("v1", "http://a:8080/invoke"))))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/v1/agents/jarvis/versions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(versionBody("v1", "http://b:8080/invoke"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("AGENT_VERSION_CONFLICT"));
    }

    @Test
    @DisplayName("endpoint 内嵌凭据或使用非 http(s) 被拒绝")
    void rejectsBadEndpoint() throws Exception {
        createAgent("jarvis");
        mockMvc.perform(post("/api/v1/agents/jarvis/versions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(versionBody("v1", "ftp://host/invoke"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("ENDPOINT_INVALID"));

        mockMvc.perform(post("/api/v1/agents/jarvis/versions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(versionBody("v2", "http://u:p@host/invoke"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("ENDPOINT_INVALID"));
    }

    @Test
    @DisplayName("scheme 非 none 却不带凭据被拒绝")
    void rejectsAuthWithoutCredential() throws Exception {
        createAgent("jarvis");
        Map<String, Object> body = versionBody("v1", "http://host/invoke");
        body.put("http_auth", Map.of("scheme", "bearer"));

        mockMvc.perform(post("/api/v1/agents/jarvis/versions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(body)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("CREDENTIAL_REQUIRED"));
    }

    @Test
    @DisplayName("引用不存在的凭据被拒绝")
    void rejectsUnknownCredential() throws Exception {
        createAgent("jarvis");
        Map<String, Object> body = versionBody("v1", "http://host/invoke");
        body.put("credential_id", "cred_missing");
        body.put("http_auth", Map.of("scheme", "bearer"));

        mockMvc.perform(post("/api/v1/agents/jarvis/versions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(body)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("CREDENTIAL_NOT_FOUND"));
    }

    @Test
    @DisplayName("请求体 JSON 语法错误返回 INVALID_JSON，而不是笼统的 500")
    void rejectsMalformedJson() throws Exception {
        mockMvc.perform(post("/api/v1/agents")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\"; \"jarvis\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_JSON"));
    }

    @Test
    @DisplayName("列表不含 spec，详情才展开完整规格")
    void listOmitsSpecAndDetailIncludesIt() throws Exception {
        createAgent("jarvis");
        mockMvc.perform(post("/api/v1/agents/jarvis/versions")
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(versionBody("v1", "http://host/invoke"))));

        mockMvc.perform(get("/api/v1/agents/jarvis/versions"))
                .andExpect(jsonPath("$.versions[0].spec").doesNotExist());

        JsonNode listed = mapper.readTree(mockMvc.perform(get("/api/v1/agents/jarvis/versions"))
                .andReturn().getResponse().getContentAsString());
        String versionId = listed.get("versions").get(0).get("id").asText();

        mockMvc.perform(get("/api/v1/agent-versions/" + versionId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.spec.endpoint").value("http://host/invoke"))
                .andExpect(jsonPath("$.spec.request_mapping.messages").value("input.messages"));
    }

    private void createAgent(String id) throws Exception {
        mockMvc.perform(post("/api/v1/agents")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"" + id + "\",\"name\":\"Jarvis\"}"))
                .andExpect(status().isCreated());
    }

    private Map<String, Object> versionBody(String version, String endpoint) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("version", version);
        body.put("endpoint", endpoint);
        body.put("protocol", "HTTP_JSON");
        body.put("method", "POST");
        body.put("request_mapping", Map.of("messages", "input.messages", "customer_id", "input.customer_id"));
        body.put("environment", "poc");
        body.put("timeout_seconds", 30.0);
        body.put("max_retries", 2);
        body.put("max_concurrency", 4);
        body.put("rate_limit_per_minute", 600);
        body.put("is_idempotent", false);
        body.put("trace_propagation", "W3C");
        return body;
    }
}
