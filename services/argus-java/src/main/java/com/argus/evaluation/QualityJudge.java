package com.argus.evaluation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 质量判定：把类型化结果 + 冻结策略翻译成 PASS / FAIL / UNKNOWN。
 *
 * <p>真值表与 Python `evaluate_quality_policy` 一致，且刻意 fail-closed：
 * <ul>
 *   <li>必要规则缺证据 → UNKNOWN；</li>
 *   <li><b>缺证据优先于已知违反</b>：只要有一条必要规则无法判定，整体就是 UNKNOWN，
 *       不能因为另一条明确违反就报 FAIL——那会掩盖"我们其实不知道"；</li>
 *   <li>可选规则违反不改变结论，但会记录在判定明细里，不隐藏；</li>
 *   <li>文本规则永远不能成为必要规则（创建时已拒绝），因此这里不会把文本当判定依据。</li>
 * </ul>
 *
 * <p>`decided = conclusion != unknown`：FAIL 是"可据以行动"的结论，UNKNOWN 不是。
 */
@Component
public class QualityJudge {

    public static final String PASS = "pass";
    public static final String FAIL = "fail";
    public static final String UNKNOWN = "unknown";

    public record RuleOutcome(
            String evaluatorId,
            String conclusion,
            String reasonCode,
            String explanation,
            Object observed,
            boolean required,
            boolean critical) {
    }

    public record ItemDecision(String datasetItemId, String conclusion, List<RuleOutcome> rules) {
    }

    public record LaunchDecision(
            String conclusion,
            boolean decided,
            List<ItemDecision> items,
            List<String> unknownReasons,
            List<String> violations) {

        public Map<String, Object> toPayload() {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("conclusion", conclusion);
            payload.put("decided", decided);
            payload.put("unknown_reasons", unknownReasons);
            payload.put("violations", violations);
            List<Map<String, Object>> rows = new ArrayList<>();
            for (ItemDecision item : items) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("dataset_item_id", item.datasetItemId());
                row.put("conclusion", item.conclusion());
                row.put("rules", item.rules().stream().map(rule -> {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("evaluator_id", rule.evaluatorId());
                    entry.put("conclusion", rule.conclusion());
                    entry.put("reason_code", rule.reasonCode());
                    entry.put("explanation", rule.explanation());
                    entry.put("observed", rule.observed());
                    entry.put("required", rule.required());
                    entry.put("critical", rule.critical());
                    return entry;
                }).toList());
                rows.add(row);
            }
            payload.put("items", rows);
            return payload;
        }
    }

    public ItemDecision decideItem(
            String datasetItemId, List<QualityRule> rules, Map<String, TypedEvaluationResult> results) {
        List<RuleOutcome> outcomes = new ArrayList<>();
        boolean unknownRequired = false;
        boolean violatedRequired = false;

        for (QualityRule rule : rules) {
            TypedEvaluationResult result = results.get(rule.evaluatorId());
            if (result == null || result.value() == null) {
                outcomes.add(new RuleOutcome(
                        rule.evaluatorId(),
                        UNKNOWN,
                        "QUALITY_EVIDENCE_MISSING",
                        "必要指标 '" + rule.evaluatorId() + "' 没有结果，证据不足",
                        null,
                        rule.required(),
                        rule.critical()));
                unknownRequired |= rule.required();
                continue;
            }

            Comparison comparison = compare(rule, result.value());
            outcomes.add(new RuleOutcome(
                    rule.evaluatorId(),
                    comparison.ok() ? PASS : FAIL,
                    comparison.ok() ? null : "QUALITY_RULE_VIOLATED",
                    comparison.explanation(),
                    result.value(),
                    rule.required(),
                    rule.critical()));
            if (!comparison.ok() && rule.required()) {
                violatedRequired = true;
            }
        }

        String conclusion;
        if (unknownRequired) {
            conclusion = UNKNOWN;
        } else if (violatedRequired) {
            conclusion = FAIL;
        } else {
            conclusion = PASS;
        }
        return new ItemDecision(datasetItemId, conclusion, outcomes);
    }

    /**
     * 汇总：**任一用例 FAIL → FAIL**；全部 PASS → PASS；其余 → UNKNOWN。
     *
     * <p>注意这里与单条目判定的优先级**相反**，不是笔误：
     * <ul>
     *   <li>条目内：缺证据优先于违反（"这条我不知道该不该判"）；</li>
     *   <li>整体：违反优先于缺证据（"已经确定有批次不达标，不该被另一批的空白退回未知"）。</li>
     * </ul>
     * 该真值表与 Python `state_machine.aggregate_quality_conclusion` 一致；
     * 两边不一致会导致同一批结果得出不同结论，进而让跨实现比较失效。
     */
    public LaunchDecision decideLaunch(List<ItemDecision> items) {
        List<String> unknownReasons = new ArrayList<>();
        List<String> violations = new ArrayList<>();
        int failures = 0;
        int passes = 0;

        for (ItemDecision item : items) {
            // 明细照旧逐规则收集：结论按条目聚合，但"为什么"必须能追到规则。
            for (RuleOutcome rule : item.rules()) {
                if (UNKNOWN.equals(rule.conclusion()) && rule.required()) {
                    unknownReasons.add(item.datasetItemId() + ":" + rule.evaluatorId() + " " + rule.explanation());
                }
                if (FAIL.equals(rule.conclusion()) && rule.required()) {
                    violations.add(item.datasetItemId() + ":" + rule.evaluatorId() + " " + rule.explanation());
                }
            }
            if (FAIL.equals(item.conclusion())) {
                failures++;
            } else if (PASS.equals(item.conclusion())) {
                passes++;
            }
        }

        String conclusion;
        if (items.isEmpty()) {
            conclusion = UNKNOWN;
            unknownReasons.add("没有可判定的用例结果");
        } else if (failures > 0) {
            conclusion = FAIL;
        } else if (passes == items.size()) {
            conclusion = PASS;
        } else {
            conclusion = UNKNOWN;
        }
        return new LaunchDecision(conclusion, !UNKNOWN.equals(conclusion), items, unknownReasons, violations);
    }

    // ---- 比较 ----

    private record Comparison(boolean ok, String explanation) {
    }

    private Comparison compare(QualityRule rule, Object observed) {
        if (">=".equals(rule.operator())) {
            double value = ((Number) observed).doubleValue();
            boolean ok = value >= rule.threshold();
            return new Comparison(ok, "实际值 " + trim(value) + (ok ? " >= " : " < ") + "阈值 " + trim(rule.threshold()));
        }
        if ("<=".equals(rule.operator())) {
            double value = ((Number) observed).doubleValue();
            boolean ok = value <= rule.threshold();
            return new Comparison(ok, "实际值 " + trim(value) + (ok ? " <= " : " > ") + "阈值 " + trim(rule.threshold()));
        }
        // 显式类型相等：布尔不与 1/0 比较，分类不排序。
        boolean sameType = sameKind(observed, rule.expectedValue());
        boolean equal = sameType && equalsValue(observed, rule.expectedValue());
        return new Comparison(
                equal,
                "实际值 " + render(observed) + " 与期望 " + render(rule.expectedValue()) + (equal ? " 一致" : " 不一致"));
    }

    private static boolean sameKind(Object left, Object right) {
        if (left == null || right == null) {
            return left == right;
        }
        if (left instanceof Number && right instanceof Number) {
            return true;
        }
        return left.getClass().equals(right.getClass());
    }

    private static boolean equalsValue(Object left, Object right) {
        if (left instanceof Number l && right instanceof Number r) {
            return l.doubleValue() == r.doubleValue();
        }
        return left.equals(right);
    }

    private static String trim(Double value) {
        if (value == null) {
            return "null";
        }
        return value == Math.rint(value) ? String.valueOf(value.longValue()) : value.toString();
    }

    private static String render(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof Double number) {
            return trim(number);
        }
        return String.valueOf(value);
    }
}
