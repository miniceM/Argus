package com.argus.credentials;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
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

/** 凭据：只进不出、可解密、被引用时不可删除。 */
@SpringBootTest
@AutoConfigureMockMvc
class CredentialApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private CredentialService service;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM agent_versions");
        jdbc.update("DELETE FROM agents");
        jdbc.update("DELETE FROM credentials");
    }

    @Test
    @DisplayName("创建凭据不回显明文；列表也不含密文")
    void createsWithoutEchoingSecret() throws Exception {
        String response = mockMvc.perform(post("/api/v1/credentials")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"jarvis-token","kind":"bearer_token","secret":{"token":"sk-live-abcd"}}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.hint").value("…abcd"))
                .andReturn()
                .getResponse()
                .getContentAsString();

        assertThat(response).doesNotContain("sk-live-abcd");
        assertThat(response).doesNotContain("ciphertext");

        mockMvc.perform(get("/api/v1/credentials"))
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.credentials[0].secret").doesNotExist());
    }

    @Test
    @DisplayName("服务端可解封出原始 secret（仅进程内）")
    void resolvesSecretInProcess() throws Exception {
        String body = mockMvc.perform(post("/api/v1/credentials")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"jarvis-token","kind":"bearer_token","secret":{"token":"sk-live-abcd"}}
                                """))
                .andReturn()
                .getResponse()
                .getContentAsString();
        String id = mapper.readTree(body).get("id").asText();

        assertThat(service.resolveSecret(id)).containsEntry("token", "sk-live-abcd");
    }

    @Test
    @DisplayName("未被引用的凭据可以删除")
    void deletesUnreferenced() throws Exception {
        String id = createCredential("sk-live-abcd");

        mockMvc.perform(delete("/api/v1/credentials/" + id)).andExpect(status().isNoContent());
        mockMvc.perform(get("/api/v1/credentials")).andExpect(jsonPath("$.count").value(0));
    }

    @Test
    @DisplayName("被 AgentVersion 引用时拒绝删除")
    void refusesDeleteWhenReferenced() throws Exception {
        String credentialId = createCredential("sk-live-abcd");
        mockMvc.perform(post("/api/v1/agents")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"id\":\"jarvis\",\"name\":\"Jarvis\"}"));

        Map<String, Object> version = new LinkedHashMap<>();
        version.put("version", "v1");
        version.put("endpoint", "http://host/invoke");
        version.put("request_mapping", Map.of("q", "input.q"));
        version.put("environment", "poc");
        version.put("credential_id", credentialId);
        version.put("http_auth", Map.of("scheme", "bearer"));
        mockMvc.perform(post("/api/v1/agents/jarvis/versions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(version)))
                .andExpect(status().isCreated());

        mockMvc.perform(delete("/api/v1/credentials/" + credentialId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("CREDENTIAL_IN_USE"));
    }

    @Test
    @DisplayName("缺少 secret 字段时明确报错")
    void requiresSecret() throws Exception {
        mockMvc.perform(post("/api/v1/credentials")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"x\",\"kind\":\"bearer_token\",\"secret\":{}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("CREDENTIAL_SECRET_REQUIRED"));
    }

    private String createCredential(String token) throws Exception {
        JsonNode body = mapper.readTree(mockMvc.perform(post("/api/v1/credentials")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"jarvis-token","kind":"bearer_token","secret":{"token":"%s"}}
                                """.formatted(token)))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString());
        return body.get("id").asText();
    }
}
