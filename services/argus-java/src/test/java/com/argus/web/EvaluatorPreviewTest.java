package com.argus.web;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/** 执行器试算端点：能跑通，且返回类型不被"数字"抹平。 */
@SpringBootTest
@AutoConfigureMockMvc
class EvaluatorPreviewTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    @DisplayName("布尔指标返回 BOOLEAN，而不是 0/1")
    void previewsBooleanResult() throws Exception {
        mockMvc.perform(post("/api/v1/evaluators/answer_present/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"output\":{\"answer\":\"已查询\"},\"expected_output\":{}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.value").value(true))
                .andExpect(jsonPath("$.data_type").value("BOOLEAN"));
    }

    @Test
    @DisplayName("分类指标返回 CATEGORICAL；升级优先于有回答")
    void previewsCategoricalResult() throws Exception {
        mockMvc.perform(post("/api/v1/evaluators/resolution_bucket/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"output\":{\"answer\":\"已解决\",\"escalated\":true}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.value").value("review"))
                .andExpect(jsonPath("$.data_type").value("CATEGORICAL"));
    }

    @Test
    @DisplayName("未知指标返回 400，而不是静默 0")
    void rejectsUnknownEvaluator() throws Exception {
        mockMvc.perform(post("/api/v1/evaluators/nope/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"output\":{}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("EVALUATOR_NOT_EXECUTABLE"));
    }
}
