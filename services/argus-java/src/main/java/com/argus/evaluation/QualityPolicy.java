package com.argus.evaluation;

import com.argus.canonical.PythonJson;
import com.argus.common.ApiException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 冻结的质量判定策略：一组规则 + 一个摘要。
 *
 * <p>三条纪律：
 * <ul>
 *   <li>策略非空，且至少一条必要规则；</li>
 *   <li>规则只能引用本次选择的指标，不能凭空判定没测过的东西；</li>
 *   <li>文本结果只能作为证据，不能作为判定项（它无法被证伪）。</li>
 * </ul>
 *
 * <p>摘要不包含 `description`：说明文字不改变判定语义，改文案不该让历史策略"变版本"。
 */
public record QualityPolicy(
        String policyId,
        String version,
        String schemaVersion,
        List<QualityRule> rules,
        String unknownHandling,
        String description) {

    public static final String SCHEMA_VERSION = "1.0";
    public static final String UNKNOWN_HANDLING_BLOCKS_RELEASE = "unknown_not_releasable";

    /** 与 Python {@code policy_digest} 一致：不含 description，但含规则全字段。 */
    public String policyDigest() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("policy_id", policyId);
        payload.put("version", version);
        payload.put("schema_version", schemaVersion);
        payload.put("rules", rules.stream().map(QualityRule::payload).toList());
        payload.put("unknown_handling", unknownHandling);
        return PythonJson.digestRaw(payload);
    }

    public Map<String, Object> toPayload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("policy_id", policyId);
        payload.put("version", version);
        payload.put("schema_version", schemaVersion);
        payload.put("rules", rules.stream().map(QualityRule::payload).toList());
        payload.put("unknown_handling", unknownHandling);
        payload.put("description", description);
        payload.put("policy_digest", policyDigest());
        return payload;
    }

    public List<String> requiredEvaluatorIds() {
        return rules.stream().filter(QualityRule::required).map(QualityRule::evaluatorId).toList();
    }

    /**
     * 默认策略：数值指标按各自冻结方向判定为必要；非数值指标只作诊断。
     *
     * <p>与 Python {@code default_quality_policy} 同构——不把复合/文本指标
     * 默认拉进 PASS/FAIL，避免新 Agent 一上来就因为"文本不达标"被挡。
     */
    public static QualityPolicy defaultPolicy(List<EvaluatorBinding> bindings) {
        List<QualityRule> rules = new ArrayList<>();
        for (EvaluatorBinding binding : bindings) {
            if ("numeric".equals(binding.resultType())) {
                String operator = "lower_is_better".equals(binding.direction()) ? "<=" : ">=";
                rules.add(QualityRule.numeric(binding.evaluatorId(), operator, binding.threshold()));
            } else {
                rules.add(QualityRule.diagnostic(binding.evaluatorId(), binding.resultType()));
            }
        }
        return freeze(
                "default-all-required",
                SCHEMA_VERSION,
                rules,
                bindings,
                "默认策略：全部诊断指标均为必要规则，按各自冻结方向判定。");
    }

    public static QualityPolicy freeze(
            String policyId,
            String version,
            List<QualityRule> rules,
            List<EvaluatorBinding> bindings,
            String description) {
        if (rules == null || rules.isEmpty()) {
            throw ApiException.badRequest("QUALITY_POLICY_EMPTY", "质量策略不能为空");
        }
        Map<String, EvaluatorBinding> byId = new LinkedHashMap<>();
        for (EvaluatorBinding binding : bindings) {
            byId.put(binding.evaluatorId(), binding);
        }
        Set<String> seen = new HashSet<>();
        for (QualityRule rule : rules) {
            if (!seen.add(rule.evaluatorId())) {
                throw ApiException.badRequest(
                        "QUALITY_POLICY_RULE_DUPLICATE", "指标 '" + rule.evaluatorId() + "' 配置了多条判定规则");
            }
            EvaluatorBinding binding = byId.get(rule.evaluatorId());
            if (binding == null) {
                throw ApiException.badRequest(
                        "QUALITY_POLICY_EVALUATOR_UNKNOWN",
                        "规则引用了本次未选择的评测指标 '" + rule.evaluatorId() + "'");
            }
            validateRule(rule, binding);
        }
        if (rules.stream().noneMatch(QualityRule::required)) {
            throw ApiException.badRequest("QUALITY_POLICY_NO_REQUIRED_RULE", "质量策略至少需要一条必要规则");
        }
        return new QualityPolicy(
                policyId, version, SCHEMA_VERSION, List.copyOf(rules),
                UNKNOWN_HANDLING_BLOCKS_RELEASE, description);
    }

    private static void validateRule(QualityRule rule, EvaluatorBinding binding) {
        if ("text".equals(binding.resultType()) && rule.required()) {
            throw ApiException.badRequest(
                    "QUALITY_POLICY_TEXT_NOT_JUDGEABLE", "文本结果只能作为证据，不能作为质量判定规则");
        }
        if (rule.required() && rule.operator() == null) {
            throw ApiException.badRequest(
                    "QUALITY_POLICY_OPERATOR_REQUIRED", "必要规则必须声明 operator");
        }
        if (rule.operator() != null) {
            boolean numericOperator = ">=".equals(rule.operator()) || "<=".equals(rule.operator());
            if (numericOperator && rule.threshold() == null) {
                throw ApiException.badRequest(
                        "QUALITY_POLICY_THRESHOLD_REQUIRED", "数值运算符必须提供 threshold");
            }
            boolean equality = "==".equals(rule.operator());
            if (equality && rule.expectedValue() == null) {
                throw ApiException.badRequest(
                        "QUALITY_POLICY_EXPECTED_REQUIRED", "== 运算符必须提供 expected_value");
            }
        }
    }
}
