package com.argus.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.argus.common.ApiException;
import com.argus.launch.LaunchRepository;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 基线绑定规则：只能绑同 Agent/同环境的终态 Launch；基线指向缺失时要明确标出。 */
class BaselineServiceTest {

    private final BaselineRepository baselines = mock(BaselineRepository.class);
    private final LaunchRepository launches = mock(LaunchRepository.class);
    private final BaselineService service = new BaselineService(baselines, launches);

    private LaunchRepository.LaunchRow launch(String agent, String env, String status) {
        return new LaunchRepository.LaunchRow(
                "launch-1", "jarvis-v2", status, "pass", agent, "v2", "ver-1",
                "ds", "ds-ver", "ds-id", "digest", env,
                "{}", "manifest-digest", "measurement", "policy", "aggregation", null,
                null, null, null, null,
                OffsetDateTime.now());
    }

    @Test
    @DisplayName("同 Agent/同环境的终态任务可以设为基线")
    void setsBaselineForTerminalLaunch() {
        when(launches.findById("launch-1")).thenReturn(Optional.of(launch("jarvis", "poc", "COMPLETED")));

        Map<String, Object> result = service.set("jarvis", "poc", "launch-1");

        verify(baselines).upsert("jarvis", "poc", "launch-1");
        assertThat(result).containsEntry("launch_id", "launch-1").containsEntry("agent_id", "jarvis");
    }

    @Test
    @DisplayName("跨 Agent 或跨环境拒绝，避免把别人的结果当基线")
    void rejectsMismatch() {
        when(launches.findById("launch-1")).thenReturn(Optional.of(launch("jarvis", "poc", "COMPLETED")));

        assertThatThrownBy(() -> service.set("other", "poc", "launch-1"))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("code", "BASELINE_AGENT_MISMATCH");
        assertThatThrownBy(() -> service.set("jarvis", "production", "launch-1"))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("code", "BASELINE_ENVIRONMENT_MISMATCH");
    }

    @Test
    @DisplayName("未结束的任务不能当基线（还在跑，结论会变）")
    void rejectsRunningLaunch() {
        when(launches.findById("launch-1")).thenReturn(Optional.of(launch("jarvis", "poc", "RUNNING")));

        assertThatThrownBy(() -> service.set("jarvis", "poc", "launch-1"))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("code", "BASELINE_NOT_TERMINAL");
    }

    @Test
    @DisplayName("基线指向的 Launch 不存在时标 missing，而不是假装有基线")
    void marksMissingLaunch() {
        when(baselines.find("jarvis", "poc")).thenReturn(Optional.of(
                new BaselineRepository.BaselineRow("jarvis", "poc", "gone", OffsetDateTime.now())));
        when(launches.findById("gone")).thenReturn(Optional.empty());

        Map<String, Object> body = service.get("jarvis", "poc");
        @SuppressWarnings("unchecked")
        Map<String, Object> baseline = (Map<String, Object>) body.get("baseline");

        assertThat(baseline).containsEntry("missing", true);
    }
}
