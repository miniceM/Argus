package com.argus.evaluation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 判定真值表：缺证据优先于已知违反，可选违反不改变结论。 */
class QualityJudgeTest {

    private final QualityJudge judge = new QualityJudge();

    private static final QualityRule INTENT = QualityRule.numeric("intent_match", ">=", 1.0);
    private static final QualityRule TOOL = QualityRule.numeric("required_tool_match", ">=", 1.0);

    @Test
    @DisplayName("全部满足 → PASS")
    void passesWhenAllSatisfied() {
        var decision = judge.decideItem(
                "i-1",
                List.of(INTENT),
                Map.of("intent_match", TypedEvaluationResult.numeric("intent_match", 1.0, null)));

        assertThat(decision.conclusion()).isEqualTo(QualityJudge.PASS);
    }

    @Test
    @DisplayName("必要规则违反 → FAIL")
    void failsWhenViolated() {
        var decision = judge.decideItem(
                "i-1",
                List.of(INTENT),
                Map.of("intent_match", TypedEvaluationResult.numeric("intent_match", 0.0, null)));

        assertThat(decision.conclusion()).isEqualTo(QualityJudge.FAIL);
        assertThat(decision.rules()).singleElement()
                .satisfies(rule -> assertThat(rule.reasonCode()).isEqualTo("QUALITY_RULE_VIOLATED"));
    }

    @Test
    @DisplayName("一条缺证据 + 一条明确违反 → UNKNOWN（缺证据优先）")
    void unknownBeatsViolation() {
        var decision = judge.decideItem(
                "i-1",
                List.of(INTENT, TOOL),
                Map.of("intent_match", TypedEvaluationResult.numeric("intent_match", 0.0, null)));

        assertThat(decision.conclusion()).isEqualTo(QualityJudge.UNKNOWN);
    }

    @Test
    @DisplayName("可选规则违反不改变结论，但记录在明细里")
    void optionalViolationDoesNotFail() {
        QualityRule diagnostic = new QualityRule(
                "answer_excerpt", null, null, null, "text", false, false,
                QualityPolicy.UNKNOWN_HANDLING_BLOCKS_RELEASE, null);
        var decision = judge.decideItem(
                "i-1",
                List.of(INTENT, diagnostic),
                Map.of(
                        "intent_match", TypedEvaluationResult.numeric("intent_match", 1.0, null),
                        "answer_excerpt", TypedEvaluationResult.text("answer_excerpt", "随便", null)));

        assertThat(decision.conclusion()).isEqualTo(QualityJudge.PASS);
        assertThat(decision.rules()).hasSize(2);
    }

    @Test
    @DisplayName("布尔结果不与字符串/数字混比")
    void booleanEqualityIsTyped() {
        QualityRule expectsTrue = new QualityRule(
                "answer_present", "==", null, Boolean.TRUE, "boolean", true, false,
                QualityPolicy.UNKNOWN_HANDLING_BLOCKS_RELEASE, null);

        assertThat(judge.decideItem(
                        "i-1", List.of(expectsTrue),
                        Map.of("answer_present", TypedEvaluationResult.bool("answer_present", true, null)))
                .conclusion()).isEqualTo(QualityJudge.PASS);

        assertThat(judge.decideItem(
                        "i-1", List.of(expectsTrue),
                        Map.of("answer_present", TypedEvaluationResult.text("answer_present", "true", null)))
                .conclusion()).isEqualTo(QualityJudge.FAIL);
    }

    @Test
    @DisplayName("Launch 汇总：FAIL 优先于 UNKNOWN；只有全部 PASS 才是 PASS")
    void aggregatesLaunchDecision() {
        var pass = judge.decideItem("i-1", List.of(INTENT),
                Map.of("intent_match", TypedEvaluationResult.numeric("intent_match", 1.0, null)));
        var fail = judge.decideItem("i-2", List.of(INTENT),
                Map.of("intent_match", TypedEvaluationResult.numeric("intent_match", 0.0, null)));
        var unknown = judge.decideItem("i-3", List.of(INTENT), Map.of());

        // 与 Python aggregate_quality_conclusion 一致：有明确违反就是 fail，
        // 不能被另一条用例的"缺证据"退回未知。
        assertThat(judge.decideLaunch(List.of(pass, fail)).conclusion()).isEqualTo(QualityJudge.FAIL);
        assertThat(judge.decideLaunch(List.of(pass, fail, unknown)).conclusion()).isEqualTo(QualityJudge.FAIL);
        // 没有违反、但有空白 → unknown（不能算"全部通过"）。
        assertThat(judge.decideLaunch(List.of(pass, unknown)).conclusion()).isEqualTo(QualityJudge.UNKNOWN);
        assertThat(judge.decideLaunch(List.of()).conclusion()).isEqualTo(QualityJudge.UNKNOWN);
        assertThat(judge.decideLaunch(List.of(pass)).decided()).isTrue();
        assertThat(judge.decideLaunch(List.of(unknown)).decided()).isFalse();
        assertThat(judge.decideLaunch(List.of(pass, fail)).decided()).isTrue();
    }
}
