package com.argus.web;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.argus.bridge.BridgeException;
import com.argus.bridge.LangfuseBridgeClient;
import com.argus.bridge.model.CandidateList;
import com.argus.bridge.model.ConnectionView;
import com.argus.bridge.model.ScoreCandidate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.mockito.ArgumentCaptor;
import com.argus.bridge.model.LangfuseCredentials;
import org.springframework.web.client.ResourceAccessException;
import static org.assertj.core.api.Assertions.assertThat;

@WebMvcTest(BridgeController.class)
class BridgeControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private LangfuseBridgeClient client;

    @Test
    void exposesConnection() throws Exception {
        given(client.connection(any())).willReturn(
                new ConnectionView(true, "p-1", "https://lf.example", "2026-11-23T00:00:00Z"));

        mockMvc.perform(get("/api/v1/bridge/connection"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.project_id").value("p-1"));
    }

    @Test
    void mapsUnreachableBridgeTo502() throws Exception {
        given(client.connection(any())).willThrow(new ResourceAccessException("connect failed"));

        mockMvc.perform(get("/api/v1/bridge/connection"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error.code").value("BRIDGE_UNREACHABLE"));
    }

    @Test
    void projectsBridgeErrorAsHttp() throws Exception {
        given(client.dataset(eq("demo"), isNull(), any()))
                .willThrow(new BridgeException("LANGFUSE_NOT_FOUND", "Langfuse 资源不存在", 404));

        mockMvc.perform(get("/api/v1/bridge/datasets/demo"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("LANGFUSE_NOT_FOUND"));
    }

    @Test
    void exposesCandidates() throws Exception {
        given(client.candidates(eq("poc"), any())).willReturn(new CandidateList("poc", 1, java.util.List.of(
                new ScoreCandidate("r-1", "e-1", "judge", "llm_as_judge", "boolean", "answer_ok", true, true, 1.0))));

        mockMvc.perform(get("/api/v1/bridge/candidates").param("environment", "poc"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.candidates[0].rule_id").value("r-1"))
                .andExpect(jsonPath("$.candidates[0].verified").value(true));
    }

    @Test
    void forwardsCredentialHeadersToBridgeClient() throws Exception {
        given(client.connection(any())).willReturn(
                new ConnectionView(true, "p-1", "https://lf.example", "2026-11-23T00:00:00Z"));

        mockMvc.perform(get("/api/v1/bridge/connection")
                        .header("X-Langfuse-Base-Url", "https://lf.example")
                        .header("X-Langfuse-Public-Key", "pk-1")
                        .header("X-Langfuse-Secret-Key", "sk-1")
                        .header("X-Langfuse-Project-Id", "p-1"))
                .andExpect(status().isOk());

        ArgumentCaptor<LangfuseCredentials> captor = ArgumentCaptor.forClass(LangfuseCredentials.class);
        verify(client).connection(captor.capture());
        LangfuseCredentials forwarded = captor.getValue();
        assertThat(forwarded.publicKey()).isEqualTo("pk-1");
        assertThat(forwarded.projectId()).isEqualTo("p-1");
    }

    @Test
    void rejectsPartialCredentialHeaders() throws Exception {
        mockMvc.perform(get("/api/v1/bridge/connection").header("X-Langfuse-Base-Url", "https://lf.example"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_CREDENTIAL_HEADERS"));
    }
}
