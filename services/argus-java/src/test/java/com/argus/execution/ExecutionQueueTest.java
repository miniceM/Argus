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
 * 租约队列的机制测试（worker 关闭，直接操作仓库）。
 *
 * <p>要验证的是"抢占唯一、崩溃可接管、迟到写入无效"——这三条决定了
 * 多实例与进程重启时任务不会丢、也不会被重复写坏。
 */
@SpringBootTest(properties = "argus.worker.enabled=false")
@AutoConfigureMockMvc
class ExecutionQueueTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ExecutionRepository executions;

    @MockitoBean
    private LangfuseBridgeClient bridge;

    private String launchId;

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("DELETE FROM execution_attempts");
        jdbc.update("DELETE FROM execution_items");
        jdbc.update("DELETE FROM experiment_launches");
        jdbc.update("DELETE FROM agent_versions");
        jdbc.update("DELETE FROM agents");

        JsonNode input = mapper.readTree("{\"sessionId\":\"s-1\",\"user_message\":\"hi\"}");
        DatasetSnapshot snapshot = new DatasetSnapshot(
                "ds", "ds-1", "2026-11-01T00:00:00+00:00", "b".repeat(64), 1,
                List.of(new DatasetItem("i-1", input, mapper.readTree("{}"), null)));
        given(bridge.dataset(eq("ds"), isNull(), any())).willReturn(snapshot);

        mockMvc.perform(post("/api/v1/agents")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"jarvis\",\"name\":\"Jarvis\"}"))
                .andExpect(status().isCreated());

        Map<String, Object> version = new LinkedHashMap<>();
        version.put("version", "v1");
        version.put("endpoint", "http://127.0.0.1:1/invoke");
        version.put("request_mapping", Map.of("sessionId", "input.sessionId"));
        version.put("environment", "poc");
        mockMvc.perform(post("/api/v1/agents/jarvis/versions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(version)))
                .andExpect(status().isCreated());

        Map<String, Object> launch = new LinkedHashMap<>();
        launch.put("agent_id", "jarvis");
        launch.put("agent_version", "v1");
        launch.put("dataset_name", "ds");
        launch.put("environment", "poc");
        launch.put("idempotency_key", "queue-1");
        String body = mockMvc.perform(LangfuseHeaders.apply(post("/api/v1/experiment-launches"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(launch)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        launchId = mapper.readTree(body).get("id").asText();

        mockMvc.perform(post("/api/v1/experiment-launches/" + launchId + "/execute"))
                .andExpect(status().isAccepted());
    }

    @Test
    @DisplayName("同一执行项只能被一个 worker 抢到")
    void claimIsExclusive() {
        List<ExecutionRepository.ItemRow> first = executions.claim("worker-a", 1, 30);
        List<ExecutionRepository.ItemRow> second = executions.claim("worker-b", 1, 30);

        assertThat(first).hasSize(1);
        assertThat(first.get(0).leaseToken()).isNotBlank();
        assertThat(second).isEmpty();
    }

    @Test
    @DisplayName("租约过期后另一 worker 可接管，旧 token 写入被拒绝")
    void expiredLeaseIsTakenOver() {
        ExecutionRepository.ItemRow first = executions.claim("worker-a", 1, 30).get(0);

        // 模拟 worker-a 崩溃：租约被推到过去，结果永不写回。
        jdbc.update("UPDATE execution_items SET lease_expires_at = now() - INTERVAL '10' SECOND WHERE id = ?",
                first.id());
        assertThat(executions.recoverExpired()).isEqualTo(1);

        ExecutionRepository.ItemRow second = executions.claim("worker-b", 1, 30).get(0);
        assertThat(second.id()).isEqualTo(first.id());
        assertThat(second.leaseToken()).isNotEqualTo(first.leaseToken());
        assertThat(second.workerId()).isEqualTo("worker-b");

        // 旧 worker 迟到的写入：租约不匹配，一行都不该改。
        int stale = executions.finishItemGuarded(
                first.id(), first.leaseToken(), "succeeded", 1, null, null, "{}", "t", 1);
        assertThat(stale).isZero();

        int fresh = executions.finishItemGuarded(
                second.id(), second.leaseToken(), "succeeded", 1, null, null, "{}", "t", 1);
        assertThat(fresh).isEqualTo(1);
        assertThat(executions.findItem(first.id()).orElseThrow().status()).isEqualTo("succeeded");
    }

    @Test
    @DisplayName("入队后状态为 QUEUED，条目为 pending；重复入队被拒绝")
    void enqueueMovesLaunchToQueued() throws Exception {
        assertThat(executions.statusOf(launchId)).contains("QUEUED");
        assertThat(executions.countByStatus(launchId, "pending")).isEqualTo(1);

        mockMvc.perform(post("/api/v1/experiment-launches/" + launchId + "/execute"))
                .andExpect(status().isConflict());
    }

    @Test
    @DisplayName("QUEUED 状态可取消，条目不再可被抢占")
    void cancellingQueuedLaunchStopsClaims() throws Exception {
        mockMvc.perform(post("/api/v1/experiment-launches/" + launchId + "/cancel"))
                .andExpect(status().isAccepted());

        assertThat(executions.statusOf(launchId)).contains("CANCELLED");
        assertThat(executions.claim("worker-a", 10, 30)).isEmpty();
    }
}
