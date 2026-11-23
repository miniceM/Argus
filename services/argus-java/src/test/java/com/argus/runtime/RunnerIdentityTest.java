package com.argus.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.argus.common.ApiException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

/** 身份不可靠时拒绝冻结：dev / latest / 空值不能成为证据的一部分。 */
class RunnerIdentityTest {

    @ParameterizedTest
    @ValueSource(strings = {"", "dev", "DEVELOPMENT", "latest", "unknown", "none", "null"})
    @DisplayName("不可靠 build_id 一律拒绝")
    void rejectsUnreliableBuildIds(String buildId) {
        RunnerIdentity identity = new RunnerIdentity("0.1.0-java", buildId, "java");

        assertThat(identity.reliable()).isFalse();
        assertThatThrownBy(identity::requireReliable)
                .isInstanceOfSatisfying(ApiException.class,
                        ex -> assertThat(ex.code()).isEqualTo("RUNNER_IDENTITY_UNAVAILABLE"));
    }

    @Test
    @DisplayName("真实 build_id 生成带 runtime 的身份块")
    void acceptsRealBuildId() {
        RunnerIdentity identity = new RunnerIdentity("0.1.0-java", "abc1234", "java");

        assertThat(identity.requireReliable())
                .containsEntry("build_id", "abc1234")
                .containsEntry("mapping_engine_version", "sha256-mapping-engine-v1")
                .containsEntry("runtime", "java");
    }
}
