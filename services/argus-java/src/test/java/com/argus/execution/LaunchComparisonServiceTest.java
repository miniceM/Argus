package com.argus.execution;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 对比语义：只钉"相对基线怎么判"，不碰数据库。 */
class LaunchComparisonServiceTest {

    @Test
    @DisplayName("pass → fail 记为回归，fail → pass 记为改善")
    void detectsRegressionAndImprovement() {
        assertThat(LaunchComparisonService.delta("pass", "fail")).isEqualTo("regressed");
        assertThat(LaunchComparisonService.delta("fail", "pass")).isEqualTo("improved");
    }

    @Test
    @DisplayName("相同结论记为 same")
    void detectsSame() {
        assertThat(LaunchComparisonService.delta("pass", "pass")).isEqualTo("same");
        assertThat(LaunchComparisonService.delta("fail", "fail")).isEqualTo("same");
        assertThat(LaunchComparisonService.delta("unknown", "unknown")).isEqualTo("same");
    }

    @Test
    @DisplayName("unknown 不当作改善/回归：证据不足与质量不合格是两件事")
    void treatsUnknownAsUnknown() {
        assertThat(LaunchComparisonService.delta("pass", "unknown")).isEqualTo("unknown");
        assertThat(LaunchComparisonService.delta("fail", "unknown")).isEqualTo("unknown");
        assertThat(LaunchComparisonService.delta("unknown", "pass")).isEqualTo("unknown");
        assertThat(LaunchComparisonService.delta(null, "pass")).isEqualTo("unknown");
    }
}
