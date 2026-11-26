package com.argus.evaluation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * 测量语义对拍：Java 加载的目录必须与 Python 导出的摘要完全一致。
 *
 * <p>目录加载时已经做过一次校验（不一致会启动失败），这里再把几个已知值钉住，
 * 防止"导出脚本本身被改坏"时静默通过。
 */
@SpringBootTest
class EvaluatorCatalogTest {

    @Autowired
    private EvaluatorCatalog catalog;

    @Test
    @DisplayName("9 个内置指标全部加载且摘要与 Python 一致")
    void loadsAllBuiltinsWithPythonDigests() {
        List<EvaluatorDefinition> all = catalog.all();
        assertThat(all).hasSize(9);
        assertThat(all).allSatisfy(definition ->
                assertThat(definition.computeContentDigest()).isEqualTo(definition.contentDigest()));

        assertThat(catalog.require("intent_match", null).contentDigest())
                .isEqualTo("28a3f1f2952419bcac0f059fc6b52cbfc2e2f434c4ce0d2144d6a51e14513c7c");
        assertThat(catalog.require("pii_safe", null).contentDigest())
                .isEqualTo("b0c442e5f77dd9414aa75029ab6798716c3b3bdbde8680691661ed1e074135d9");
    }

    @Test
    @DisplayName("默认选中的四个诊断指标与 Python 一致")
    void defaultSelectedMatchesPython() {
        assertThat(catalog.defaultSelected().stream().map(EvaluatorDefinition::id).toList())
                .containsExactlyInAnyOrder("intent_match", "required_tool_match", "escalation_match", "pii_safe");
    }

    @Test
    @DisplayName("内置指标的执行器已实现：标 FROZEN_VERIFIED 且可作为发布证据")
    void builtinBindingsAreVerifiedAndReleaseEligible() {
        assertThat(catalog.all()).allSatisfy(definition -> {
            EvaluatorBinding binding = EvaluatorBinding.freeze(definition, java.util.Map.of());
            assertThat(binding.contractStatus()).isEqualTo(EvaluatorBinding.STATUS_VERIFIED);
            assertThat(binding.releaseEligible()).isTrue();
            assertThat(binding.eligibilityReasons()).isEmpty();
        });
    }
}
