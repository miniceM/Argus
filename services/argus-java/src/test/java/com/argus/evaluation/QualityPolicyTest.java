package com.argus.evaluation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.argus.common.ApiException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/** 质量策略摘要对拍与判定约束。 */
@SpringBootTest
class QualityPolicyTest {

    @Autowired
    private EvaluatorCatalog catalog;

    private static final Map<String, Object> RUNNER =
            Map.of("runner_version", "0.1.0-java", "build_id", "test-build-001");

    @Test
    @DisplayName("policy_digest 与 Python 一致：不含 description、含规则全字段")
    void policyDigestMatchesPython() {
        EvaluatorBinding intent = EvaluatorBinding.freeze(catalog.require("intent_match", null), RUNNER);
        EvaluatorBinding tools = EvaluatorBinding.freeze(catalog.require("required_tool_match", null), RUNNER);

        QualityPolicy policy = QualityPolicy.freeze(
                "default-all-required",
                "1.0",
                List.of(
                        QualityRule.numeric("intent_match", ">=", 1.0),
                        QualityRule.numeric("required_tool_match", ">=", 1.0)),
                List.of(intent, tools),
                "默认策略：全部诊断指标均为必要规则，按各自冻结方向判定。");

        assertThat(policy.policyDigest())
                .isEqualTo("sha256:2af70fedb13a496815ea0ff7f3c6d8033f3916fffd1719613bf793113052e924");
    }

    @Test
    @DisplayName("改描述不改变摘要，改阈值必须改变摘要")
    void descriptionIsNotPartOfDigestButThresholdIs() {
        EvaluatorBinding intent = EvaluatorBinding.freeze(catalog.require("intent_match", null), RUNNER);

        QualityPolicy base = QualityPolicy.freeze(
                "p", "1.0", List.of(QualityRule.numeric("intent_match", ">=", 0.8)), List.of(intent), "A");
        QualityPolicy renamed = QualityPolicy.freeze(
                "p", "1.0", List.of(QualityRule.numeric("intent_match", ">=", 0.8)), List.of(intent), "B");
        QualityPolicy tightened = QualityPolicy.freeze(
                "p", "1.0", List.of(QualityRule.numeric("intent_match", ">=", 0.9)), List.of(intent), "A");

        assertThat(renamed.policyDigest()).isEqualTo(base.policyDigest());
        assertThat(tightened.policyDigest()).isNotEqualTo(base.policyDigest());
    }

    @Test
    @DisplayName("测量摘要不受阈值影响（measurement 与 judgement 分离）")
    void measurementDigestIgnoresJudgementFields() {
        EvaluatorBinding binding = EvaluatorBinding.freeze(catalog.require("intent_match", null), RUNNER);
        EvaluatorBinding tightened = new EvaluatorBinding(
                binding.evaluatorId(),
                binding.version(),
                binding.scope(),
                binding.resultType(),
                0.5,
                "lower_is_better",
                true,
                binding.inputContract(),
                binding.outputContract(),
                binding.params(),
                binding.definitionDigest(),
                binding.implementationRef(),
                binding.executorType(),
                binding.artifact(),
                binding.categoryValues(),
                binding.normalizationRule(),
                binding.runner(),
                binding.composedOf(),
                binding.contractStatus(),
                binding.releaseEligible(),
                binding.eligibilityReasons(),
                binding.bindingId());

        assertThat(tightened.measurementDigest()).isEqualTo(binding.measurementDigest());
        assertThat(tightened.bindingDigest()).isNotEqualTo(binding.bindingDigest());
    }

    @Test
    @DisplayName("文本指标不能作为必要判定规则")
    void textCannotBeRequired() {
        EvaluatorBinding text = EvaluatorBinding.freeze(catalog.require("answer_excerpt", null), RUNNER);
        assertThatThrownBy(() -> QualityPolicy.freeze(
                        "p", "1.0", List.of(QualityRule.numeric("answer_excerpt", ">=", 1.0)), List.of(text), null))
                .isInstanceOfSatisfying(ApiException.class,
                        ex -> assertThat(ex.code()).isEqualTo("QUALITY_POLICY_TEXT_NOT_JUDGEABLE"));
    }

    @Test
    @DisplayName("默认策略：数值必要、非数值诊断")
    void defaultPolicyTreatsNonNumericAsDiagnostic() {
        List<EvaluatorBinding> bindings = catalog.defaultSelected().stream()
                .map(definition -> EvaluatorBinding.freeze(definition, RUNNER))
                .toList();
        QualityPolicy policy = QualityPolicy.defaultPolicy(bindings);

        assertThat(policy.requiredEvaluatorIds()).hasSize(4);
        assertThat(policy.rules()).allSatisfy(rule -> {
            assertThat(rule.required()).isTrue();
            assertThat(rule.operator()).isEqualTo(">=");
        });
    }
}
