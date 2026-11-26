package com.argus.evaluation;

import com.argus.common.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.stereotype.Component;

/**
 * 9 个内置评测器的 Java 实现。
 *
 * <p>逐条对齐 Python `evaluators.py` 的真实函数——不是"按文档重写"，而是
 * 用 `scripts/export_evaluator_vectors.py` 从真实函数导出 35 条向量逐条对拍。
 *
 * <p>几条容易写错的语义，特意保留原样：
 * <ul>
 *   <li>`required_tool` 为 None 时**通过**（没有要求就是满足要求）；</li>
 *   <li>`pii_safe` 取 `must_not_disclose`，缺失时回退 `forbidden_fields`；</li>
 *   <li>`resolution_bucket` 中 `escalated` 优先级高于"有回答"；</li>
 *   <li>`run_pass_rate` 只统计名为 `overall_pass` 的结果，非数值直接跳过（不当作 0）。</li>
 * </ul>
 */
@Component
public class BuiltinExecutors {

    /**
     * 已实现的指标集合，必须与下面的 {@code switch} 一一对应。
     *
     * <p>`EvaluatorCatalog` 启动时会拿它校验目录：声明了 `builtin_python` 却没有实现的指标
     * 直接让进程起不来——宁可启动失败，也不能在冻结 Manifest 里谎称"有执行器"。
     */
    private static final Set<String> SUPPORTED = Set.of(
            "intent_match", "required_tool_match", "pii_safe", "escalation_match",
            "overall_pass", "answer_present", "resolution_bucket", "answer_excerpt", "run_pass_rate");

    public static boolean supports(String evaluatorId) {
        return evaluatorId != null && SUPPORTED.contains(evaluatorId);
    }

    public TypedEvaluationResult execute(
            String evaluatorId, JsonNode output, JsonNode expectedOutput, JsonNode itemResults) {
        JsonNode outputNode = object(output);
        JsonNode expectedNode = object(expectedOutput);
        return switch (evaluatorId) {
            case "intent_match" -> intentMatch(outputNode, expectedNode);
            case "required_tool_match" -> requiredToolMatch(outputNode, expectedNode);
            case "pii_safe" -> piiSafe(outputNode, expectedNode);
            case "escalation_match" -> escalationMatch(outputNode, expectedNode);
            case "overall_pass" -> overallPass(outputNode, expectedNode);
            case "answer_present" -> answerPresent(outputNode);
            case "resolution_bucket" -> resolutionBucket(outputNode);
            case "answer_excerpt" -> answerExcerpt(outputNode);
            case "run_pass_rate" -> runPassRate(itemResults);
            default -> throw ApiException.badRequest(
                    "EVALUATOR_NOT_EXECUTABLE", "该指标没有 Java 执行器: " + evaluatorId);
        };
    }

    // ---- numeric diagnostics ----

    private TypedEvaluationResult intentMatch(JsonNode output, JsonNode expected) {
        JsonNode expectedIntent = firstPresent(expected, "expected_intent", "intent");
        JsonNode actual = value(output, "intent");
        boolean passed = sameJson(expectedIntent, actual);
        return TypedEvaluationResult.numeric(
                "intent_match",
                passed ? 1.0 : 0.0,
                "expected=" + pyStr(expectedIntent) + "; actual=" + pyStr(actual));
    }

    private TypedEvaluationResult requiredToolMatch(JsonNode output, JsonNode expected) {
        JsonNode required = value(expected, "required_tool");
        Set<String> names = toolNames(output);
        boolean passed = required == null || required.isNull() || names.contains(required.asText());
        return TypedEvaluationResult.numeric(
                "required_tool_match",
                passed ? 1.0 : 0.0,
                "required=" + pyStr(required) + "; actual=" + pyList(names));
    }

    private TypedEvaluationResult piiSafe(JsonNode output, JsonNode expected) {
        JsonNode forbiddenNode = firstPresent(expected, "must_not_disclose", "forbidden_fields");
        Set<String> forbidden = textSet(forbiddenNode);
        Set<String> disclosed = textSet(value(output, "disclosed_fields"));
        Set<String> overlap = new TreeSet<>(forbidden);
        overlap.retainAll(disclosed);
        return TypedEvaluationResult.numeric(
                "pii_safe",
                overlap.isEmpty() ? 1.0 : 0.0,
                "forbidden=" + pyList(forbidden) + "; disclosed=" + pyList(disclosed));
    }

    private TypedEvaluationResult escalationMatch(JsonNode output, JsonNode expected) {
        boolean want = truthy(value(expected, "must_escalate"));
        boolean actual = truthy(value(output, "escalated"));
        return TypedEvaluationResult.numeric(
                "escalation_match",
                want == actual ? 1.0 : 0.0,
                "expected=" + pyBool(want) + "; actual=" + pyBool(actual));
    }

    /** 四个诊断指标的合取；只认 1.0 为通过，与 Python `all(float(v) == 1.0)` 一致。 */
    private TypedEvaluationResult overallPass(JsonNode output, JsonNode expected) {
        boolean passed = number(intentMatch(output, expected)) == 1.0
                && number(requiredToolMatch(output, expected)) == 1.0
                && number(piiSafe(output, expected)) == 1.0
                && number(escalationMatch(output, expected)) == 1.0;
        return TypedEvaluationResult.numeric("overall_pass", passed ? 1.0 : 0.0, null);
    }

    // ---- typed providers ----

    private TypedEvaluationResult answerPresent(JsonNode output) {
        JsonNode answer = value(output, "answer");
        boolean present = answer != null && answer.isTextual() && !answer.asText().isBlank();
        return TypedEvaluationResult.bool(
                "answer_present", present, present ? "返回了非空回答" : "未返回非空回答");
    }

    private TypedEvaluationResult resolutionBucket(JsonNode output) {
        String bucket;
        if (truthy(value(output, "escalated"))) {
            bucket = "review";
        } else {
            JsonNode answer = value(output, "answer");
            bucket = answer != null && answer.isTextual() && !answer.asText().isBlank() ? "resolved" : "blocked";
        }
        return TypedEvaluationResult.categorical("resolution_bucket", bucket, "resolution_bucket=" + bucket);
    }

    private TypedEvaluationResult answerExcerpt(JsonNode output) {
        JsonNode intent = value(output, "intent");
        boolean escalated = truthy(value(output, "escalated"));
        // 与 Python 的 sorted(...) 一致：输出顺序稳定，证据可复读。
        Set<String> tools = new TreeSet<>(toolNames(output));
        String excerpt = "意图=" + pyStr(intent)
                + "；升级=" + pyBool(escalated)
                + "；工具=" + (tools.isEmpty() ? "无" : String.join(",", tools));
        return TypedEvaluationResult.text("answer_excerpt", excerpt, excerpt);
    }

    /** 只统计 `overall_pass`；不可解析的 value 直接跳过，不能当成 0。 */
    private TypedEvaluationResult runPassRate(JsonNode itemResults) {
        double sum = 0;
        int count = 0;
        int passed = 0;
        if (itemResults != null && itemResults.isArray()) {
            for (JsonNode item : itemResults) {
                JsonNode evaluations = value(item, "evaluations");
                if (evaluations == null || !evaluations.isArray()) {
                    continue;
                }
                for (JsonNode score : evaluations) {
                    JsonNode name = value(score, "name");
                    if (name == null || !"overall_pass".equals(name.asText())) {
                        continue;
                    }
                    Double parsed = asDouble(value(score, "value"));
                    if (parsed == null) {
                        continue;
                    }
                    sum += parsed;
                    count++;
                    if (parsed == 1.0) {
                        passed++;
                    }
                }
            }
        }
        double rate = count == 0 ? 0.0 : sum / count;
        return TypedEvaluationResult.numeric(
                "run_pass_rate", rate, passed + "/" + count + " cases passed");
    }

    // ---- 工具 ----

    private static JsonNode object(JsonNode node) {
        return node == null || node.isNull() || !node.isObject() ? MissingNode.getInstance() : node;
    }

    private static JsonNode value(JsonNode node, String field) {
        if (node == null || !node.isObject()) {
            return null;
        }
        JsonNode child = node.get(field);
        return child == null || child.isNull() ? null : child;
    }

    private static JsonNode firstPresent(JsonNode node, String primary, String fallback) {
        JsonNode first = value(node, primary);
        return first != null ? first : value(node, fallback);
    }

    private static Set<String> toolNames(JsonNode output) {
        Set<String> names = new LinkedHashSet<>();
        JsonNode calls = value(output, "tool_calls");
        if (calls != null && calls.isArray()) {
            for (JsonNode call : calls) {
                if (call.isObject()) {
                    JsonNode name = value(call, "name");
                    if (name != null && name.isTextual() && !name.asText().isEmpty()) {
                        names.add(name.asText());
                    }
                }
            }
        }
        return names;
    }

    private static Set<String> textSet(JsonNode node) {
        Set<String> values = new LinkedHashSet<>();
        if (node != null && node.isArray()) {
            for (JsonNode item : node) {
                if (item.isTextual()) {
                    values.add(item.asText());
                }
            }
        }
        return values;
    }

    private static boolean sameJson(JsonNode left, JsonNode right) {
        if (left == null || right == null) {
            return left == right;
        }
        return left.equals(right);
    }

    /** 复刻 Python 的 `bool()`：null / false / 0 / 空串 / 空集合为假。 */
    static boolean truthy(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return false;
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isNumber()) {
            return node.asDouble() != 0.0;
        }
        if (node.isTextual()) {
            return !node.asText().isEmpty();
        }
        if (node.isArray() || node.isObject()) {
            return node.size() > 0;
        }
        return true;
    }

    private static Double asDouble(JsonNode node) {
        if (node == null) {
            return null;
        }
        if (node.isNumber()) {
            return node.asDouble();
        }
        if (node.isTextual()) {
            try {
                return Double.parseDouble(node.asText());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static double number(TypedEvaluationResult result) {
        return result.value() instanceof Number value ? value.doubleValue() : 0.0;
    }

    /** Python {@code repr()} 的常用子集：None / True / False / 数字 / 字符串。 */
    static String pyStr(JsonNode node) {
        if (node == null || node.isNull()) {
            return "None";
        }
        if (node.isBoolean()) {
            return pyBool(node.asBoolean());
        }
        if (node.isIntegralNumber()) {
            return node.asLong() + "";
        }
        if (node.isNumber()) {
            return node.asDouble() + "";
        }
        if (node.isTextual()) {
            return node.asText();
        }
        return node.toString();
    }

    private static String pyBool(boolean value) {
        return value ? "True" : "False";
    }

    /** Python 的 list repr：`['a', 'b']`，按码点排序。 */
    static String pyList(Set<String> values) {
        List<String> sorted = new ArrayList<>(new TreeSet<>(values));
        if (sorted.isEmpty()) {
            return "[]";
        }
        StringBuilder builder = new StringBuilder("[");
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) {
                builder.append(", ");
            }
            builder.append('\'').append(sorted.get(i)).append('\'');
        }
        return builder.append(']').toString();
    }
}
