package com.argus.evaluation;

import com.argus.canonical.PythonJson;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一个已冻结的评测指标执行身份（Manifest 中 `evaluators[]` 的元素）。
 *
 * <p>与 Python 的结构逐键对齐，但有两处**刻意的诚实标注**：
 * <ul>
 *   <li>`contract_status = FROZEN_SEMANTICS_PENDING_EXECUTOR`：测量语义已冻结，
 *       但 Java 执行器尚未实现，不能宣称 `FROZEN_VERIFIED`；</li>
 *   <li>`release_eligible = false`，原因 `EXECUTOR_NOT_IMPLEMENTED`：
 *       没有执行器的指标不能作为发布证据。</li>
 * </ul>
 * 这两个标记让"结构已就绪"与"能力已交付"在数据上可区分。
 */
public record EvaluatorBinding(
        String evaluatorId,
        String version,
        String scope,
        String resultType,
        double threshold,
        String direction,
        boolean critical,
        Map<String, Object> inputContract,
        Map<String, Object> outputContract,
        Map<String, Object> params,
        String definitionDigest,
        String implementationRef,
        String executorType,
        Map<String, Object> artifact,
        List<String> categoryValues,
        Map<String, Object> normalizationRule,
        Map<String, Object> runner,
        List<String> composedOf,
        String contractStatus,
        boolean releaseEligible,
        List<String> eligibilityReasons,
        String bindingId) {

    public static final String STATUS_SEMANTICS_FROZEN = "FROZEN_SEMANTICS_PENDING_EXECUTOR";
    public static final String REASON_EXECUTOR_MISSING = "EXECUTOR_NOT_IMPLEMENTED";

    public static EvaluatorBinding freeze(EvaluatorDefinition definition, Map<String, Object> runner) {
        String definitionDigest = definition.definitionDigest();
        Map<String, Object> artifact = new LinkedHashMap<>();
        artifact.put("kind", "frozen_semantics");
        artifact.put("locator", "evaluator-catalog.json:" + definition.id() + "@" + definition.version());
        artifact.put("digest", definitionDigest);
        artifact.put("runtime", "java");
        artifact.put("dependencies", List.of());

        List<String> reasons = List.of(REASON_EXECUTOR_MISSING);

        Map<String, Object> seed = new LinkedHashMap<>();
        seed.put("evaluator_id", definition.id());
        seed.put("version", definition.version());
        seed.put("definition_digest", definitionDigest);
        seed.put("artifact", artifact);
        seed.put("runner", runner);
        String bindingId = "bind_" + PythonJson.digestRaw(seed).substring("sha256:".length(), "sha256:".length() + 16);

        return new EvaluatorBinding(
                definition.id(),
                definition.version(),
                definition.scope(),
                definition.resultType(),
                definition.threshold(),
                definition.direction(),
                definition.critical(),
                definition.inputContract(),
                definition.outputContract(),
                Map.of(),
                definitionDigest,
                definition.implementationRef(),
                definition.executorType(),
                artifact,
                definition.categoryValues(),
                normalizationRule(definition),
                runner,
                List.of(),
                STATUS_SEMANTICS_FROZEN,
                false,
                reasons,
                bindingId);
    }

    /** 冻结版本唯一授权的归一化规则；未授权时返回 null（文本与无序分类永不数值化）。 */
    static Map<String, Object> normalizationRule(EvaluatorDefinition definition) {
        if ("boolean".equals(definition.resultType())) {
            return Map.of("kind", "boolean", "true_value", 1.0, "false_value", 0.0);
        }
        if ("categorical".equals(definition.resultType())
                && definition.orderedCategoryValues() != null
                && !definition.orderedCategoryValues().isEmpty()) {
            Map<String, Object> mapping = new LinkedHashMap<>();
            int index = 0;
            for (String value : definition.orderedCategoryValues()) {
                mapping.put(value, (double) index);
                index++;
            }
            return Map.of("kind", "ordered_category", "mapping", mapping);
        }
        return null;
    }

    /** 绑定摘要的输入：包含执行身份（artifact / runner）与判定前字段。 */
    public Map<String, Object> bindingPayload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("evaluator_id", evaluatorId);
        payload.put("version", version);
        payload.put("scope", scope);
        payload.put("result_type", resultType);
        payload.put("threshold", threshold);
        payload.put("direction", direction);
        payload.put("critical", critical);
        payload.put("input_contract", inputContract);
        payload.put("output_contract", outputContract);
        payload.put("params", params);
        payload.put("category_values", categoryValues == null || categoryValues.isEmpty() ? null : categoryValues);
        payload.put("normalization_rule", normalizationRule);
        payload.put("definition_digest", definitionDigest);
        payload.put("content_digest", definitionDigest.split(":", 2)[1]);
        payload.put("implementation_ref", implementationRef);
        payload.put("executor_type", executorType);
        payload.put("artifact", artifact);
        payload.put("runner", runner);
        payload.put("composed_of", composedOf);
        payload.put("contract_status", contractStatus);
        return payload;
    }

    public String bindingDigest() {
        return PythonJson.digestRaw(bindingPayload());
    }

    /**
     * "测了什么"的摘要：剔除阈值/方向/关键标记。
     *
     * <p>这是 Issue #83 的核心：改阈值只会让 policy digest 变，
     * measurement digest 保持不变，于是"收紧了判定"不会被误报成"Agent 回归"。
     */
    public Map<String, Object> measurementPayload() {
        Map<String, Object> payload = bindingPayload();
        payload.remove("threshold");
        payload.remove("direction");
        payload.remove("critical");
        return payload;
    }

    public String measurementDigest() {
        return PythonJson.digestRaw(measurementPayload());
    }

    /** 写入 Manifest 的完整条目（键名与 Python {@code EvaluatorBinding.to_payload} 一致）。 */
    public Map<String, Object> toPayload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", evaluatorId);
        payload.put("version", version);
        payload.put("scope", scope);
        payload.put("threshold", threshold);
        payload.put("params", params);
        payload.put("direction", direction);
        payload.put("critical", critical);
        payload.put("name", evaluatorId);
        payload.put("binding_id", bindingId);
        payload.put("binding_schema_version", "1.2");
        payload.put("result_type", resultType);
        payload.put("content_digest", definitionDigest.split(":", 2)[1]);
        payload.put("input_contract", inputContract);
        payload.put("output_contract", outputContract);
        payload.put("category_values", categoryValues == null || categoryValues.isEmpty() ? null : categoryValues);
        payload.put("normalization_rule", normalizationRule);
        payload.put("definition_digest", definitionDigest);
        payload.put("implementation_ref", implementationRef);
        payload.put("executor_type", executorType);
        payload.put("implementation_artifact", artifact);
        payload.put("runner", runner);
        payload.put("composed_of", composedOf);
        payload.put("contract_status", contractStatus);
        payload.put("binding_digest", bindingDigest());
        payload.put("verification_status", "RECORDED");
        payload.put("release_eligible", releaseEligible);
        payload.put("eligibility_reasons", eligibilityReasons);
        return payload;
    }
}
