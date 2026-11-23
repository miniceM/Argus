package com.argus.evaluation;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.util.LinkedHashSet;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * 执行器对拍：同一份输入，Java 与 Python 真实函数必须给出同一个结果。
 *
 * <p>向量由 `scripts/export_evaluator_vectors.py` 从 `evaluators.py` 直接调用生成，
 * 不是手写期望值。改语义（哪怕只是回退分支）会立刻让这里变红。
 *
 * <p>比较范围：`value` 与 `data_type` 严格相等；`comment` 只要求"该有就有"
 * （它是人读文本，不参与摘要，措辞差异不影响证据可比性）。
 */
class EvaluatorVectorsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static JsonNode vectors;
    private static final BuiltinExecutors EXECUTORS = new BuiltinExecutors();

    @BeforeAll
    static void load() throws Exception {
        try (InputStream in = EvaluatorVectorsTest.class.getResourceAsStream("/evaluator-vectors.json")) {
            assertThat(in).as("evaluator-vectors.json 应由导出脚本生成").isNotNull();
            vectors = MAPPER.readTree(in).get("vectors");
        }
    }

    static Iterable<JsonNode> cases() {
        Set<String> seen = new LinkedHashSet<>();
        java.util.List<JsonNode> rows = new java.util.ArrayList<>();
        vectors.forEach(row -> {
            rows.add(row);
            seen.add(row.get("evaluator_id").asText());
        });
        assertThat(seen).as("九个内置指标都应覆盖").hasSize(9);
        return rows;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    @DisplayName("与 Python 真实函数逐条一致")
    void matchesPython(JsonNode row) {
        String evaluatorId = row.get("evaluator_id").asText();
        JsonNode input = row.get("input");
        JsonNode expected = row.get("expected");

        TypedEvaluationResult actual = EXECUTORS.execute(
                evaluatorId,
                input.get("output"),
                input.get("expected_output"),
                input.get("item_results"));

        assertThat(actual.evaluatorId()).isEqualTo(evaluatorId);
        assertThat(actual.dataType()).isEqualTo(normalizeType(expected.get("data_type")));
        assertSameValue(row.get("case").asText(), expected.get("value"), actual.value());

        if (expected.get("comment") != null && !expected.get("comment").isNull()) {
            assertThat(actual.comment()).as("有期望 comment 时应产出说明").isNotBlank();
        }
    }

    @Test
    @DisplayName("未知指标明确报错，而不是静默返回 0")
    void rejectsUnknownEvaluator() {
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> EXECUTORS.execute("not_a_metric", MAPPER.createObjectNode(), MAPPER.createObjectNode(), null))
                .isInstanceOfSatisfying(com.argus.common.ApiException.class,
                        ex -> assertThat(ex.code()).isEqualTo("EVALUATOR_NOT_EXECUTABLE"));
    }

    private static String normalizeType(JsonNode node) {
        // Python 的 numeric 结果 data_type 为 None；Java 用显式 NUMERIC 表达同一件事。
        return node == null || node.isNull() ? TypedEvaluationResult.NUMERIC : node.asText();
    }

    private static void assertSameValue(String label, JsonNode expected, Object actual) {
        assertThat(actual).as(label + " 不应为空").isNotNull();
        if (expected.isNumber()) {
            assertThat(actual).as(label).isInstanceOf(Number.class);
            assertThat(((Number) actual).doubleValue()).as(label).isEqualTo(expected.asDouble());
        } else if (expected.isBoolean()) {
            assertThat(actual).as(label).isEqualTo(expected.asBoolean());
        } else {
            assertThat(actual).as(label).isEqualTo(expected.asText());
        }
    }
}
