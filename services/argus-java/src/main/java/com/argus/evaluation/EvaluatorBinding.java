package com.argus.evaluation;

import com.argus.canonical.PythonJson;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一个已冻结的评测指标执行身份（Manifest 中 `evaluators[]` 的元素）。
 *
 * <p>与 Python 的结构逐键对齐，状态按**执行器是否真的存在**如实标注：
 * <ul>
 *   <li>内置指标（`executor_type = builtin_python`）：`BuiltinExecutors` 已逐条移植并经向量对拍，
 *       标 `FROZEN_VERIFIED` + `release_eligible = true`——与 Python 侧一致；</li>
 *   <li>其它执行器（如将来的托管评分）：标 `FROZEN_SEMANTICS_PENDING_EXECUTOR` +
 *       `release_eligible = false`、原因 `EXECUTOR_NOT_IMPLEMENTED`。</li>
 * </ul>
 * 这两个标记让"结构已就绪"与"能力已交付"在数据上可区分，而不是一刀切地乐观或保守。
 * 目录里声明 `builtin_python` 却没有实现时，`EvaluatorCatalog` 会在启动时直接失败。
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

    /** 执行器已实现并经对拍：可作为发布证据。 */
    public static final String STATUS_VERIFIED = "FROZEN_VERIFIED";
    /** 语义已冻结、但 Java 没有执行器：不能宣称已验证。 */
    public static final String STATUS_PENDING_EXECUTOR = "FROZEN_SEMANTICS_PENDING_EXECUTOR";
    public static final String REASON_EXECUTOR_MISSING = "EXECUTOR_NOT_IMPLEMENTED";
    private static final String EXECUTOR_BUILTIN = "builtin_python";

    public static EvaluatorBinding freeze(EvaluatorDefinition definition, Map<String, Object> runner) {
        String definitionDigest = definition.definitionDigest();
        Map<String, Object> artifact = new LinkedHashMap<>();
        artifact.put("kind", "frozen_semantics");
        artifact.put("locator", "evaluator-catalog.json:" + definition.id() + "@" + definition.version());
        artifact.put("digest", definitionDigest);
        artifact.put("runtime", "java");
        artifact.put("dependencies", List.of());

        // 内置指标的执行器已经实现（BuiltinExecutors 覆盖全部 9 个，目录加载时校验过），
        // 如实标"已验证 + 可作发布证据"；非内置执行器（将来的托管评分）仍保守标注。
        boolean executable = EXECUTOR_BUILTIN.equals(definition.executorType());
        String contractStatus = executable ? STATUS_VERIFIED : STATUS_PENDING_EXECUTOR;
        boolean releaseEligible = executable;
        List<String> reasons = executable ? List.of() : List.of(REASON_EXECUTOR_MISSING);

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
                contractStatus,
                releaseEligible,
                reasons,
                bindingId);
    }

    public static final String EXECUTOR_MANAGED = "langfuse_managed";
    public static final String REASON_MANAGED_NOT_EXECUTED = "MANAGED_SCORE_NOT_EXECUTED_BY_ARGUS";

    /**
     * 托管评分绑定：Argus 不执行它，只从 Langfuse 读该 Rule 产出的 EVAL Score 并采纳为证据。
     *
     * <p>状态仍标 `FROZEN_SEMANTICS_PENDING_EXECUTOR` + `release_eligible=false`：
     * "能采纳 Langfuse 的分数"不等于"Argus 能独立复现这个测量"。把这两件事标成一样，
     * 会让发布门禁误以为该指标的证据是本地可复算的。
     */
    public static EvaluatorBinding managed(
            String evaluatorId,
            String resultType,
            double threshold,
            String direction,
            boolean critical,
            Map<String, Object> params,
            Map<String, Object> runner) {
        String version = "1.0.0";
        String scoreName = String.valueOf(params.getOrDefault("score_name", evaluatorId));

        Map<String, Object> artifact = new LinkedHashMap<>();
        artifact.put("kind", "managed_score");
        artifact.put("locator", "langfuse:score:" + scoreName);
        artifact.put("runtime", "langfuse");
        artifact.put("dependencies", List.of());

        Map<String, Object> seed = new LinkedHashMap<>();
        seed.put("evaluator_id", evaluatorId);
        seed.put("version", version);
        seed.put("params", params);
        seed.put("runner", runner);
        // 托管评分没有 catalog 定义，但 binding 的 content_digest 仍需要一个稳定来源：
        // 用 score_name / rule_id / 参数算摘要——它们变了，测量语义就确实变了。
        String definitionDigest = PythonJson.digestRaw(seed);
        String bindingId = "bind_" + definitionDigest
                .substring("sha256:".length(), "sha256:".length() + 16);

        return new EvaluatorBinding(
                evaluatorId,
                version,
                "item",
                resultType,
                threshold,
                direction,
                critical,
                Map.of(),
                Map.of(),
                params,
                definitionDigest,
                "langfuse:score:" + scoreName,
                EXECUTOR_MANAGED,
                artifact,
                null,
                null,
                runner,
                List.of(),
                STATUS_PENDING_EXECUTOR,
                false,
                List.of(REASON_MANAGED_NOT_EXECUTED),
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
