package com.argus.web;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.argus.bridge.BridgeException;
import com.argus.bridge.LangfuseBridgeClient;
import com.argus.bridge.model.ConnectionView;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.ResourceAccessException;

@WebMvcTest(BridgeController.class)
class BridgeControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private LangfuseBridgeClient client;

    @Test
    void exposesConnection() throws Exception {
        given(client.connection()).willReturn(
                new ConnectionView(true, "p-1", "https://lf.example", "2026-11-23T00:00:00Z"));

        mockMvc.perform(get("/api/v1/bridge/connection"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.project_id").value("p-1"));
    }

    @Test
    void mapsUnreachableBridgeTo502() throws Exception {
        given(client.connection()).willThrow(new ResourceAccessException("connect failed"));

        mockMvc.perform(get("/api/v1/bridge/connection"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error.code").value("BRIDGE_UNREACHABLE"));
    }

    @Test
    void projectsBridgeErrorAsHttp() throws Exception {
        given(client.dataset(eq("demo"), isNull()))
                .willThrow(new BridgeException("LANGFUSE_NOT_FOUND", "Langfuse 资源不存在", 404));

        mockMvc.perform(get("/api/v1/bridge/datasets/demo"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("LANGFUSE_NOT_FOUND"));
    }
}
