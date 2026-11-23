package com.argus.launch;

import com.argus.bridge.model.DatasetSnapshot;
import com.argus.canonical.PythonJson;
import com.argus.evaluation.EvaluatorBinding;
import com.argus.evaluation.QualityPolicy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 组装四维冻结 Manifest。
 *
 * <p>结构对齐 Python `manifest.py`：`schema_version` / `dataset` / `langfuse_connection` /
 * `comparison` / `agent` / `evaluators` / `quality_policy` / `measurement_digest` /
 * `runner` / `execution_policy` / `contract_digests`。
 *
 * <p>三个契约摘要彼此独立，这是"改了阈值不要误报成 Agent 回归"的结构基础：
 * <ul>
 *   <li>{@code measurement} — 测了什么（绑定 + 环境 + Runner 身份）；</li>
 *   <li>{@code quality_policy} — 怎么判（阈值/运算符/必要性与关键性）；</li>
 *   <li>{@code aggregation_comparison} — 怎么汇总与比较（分母、覆盖率、分类算法）。</li>
 * </ul>
 */
public final class ManifestBuilder {

    public static final String MANIFEST_SCHEMA_VERSION = "1.2";
    public static final String COMPARISON_CONTRACT_SCHEMA_VERSION = "comparison-contract-1";
    public static final String COMPARISON_POLICY_VERSION = "comparison-v1";

    /** 与 Python {@code comparison_contracts.AGGREGATION_CONTRACT} 逐字一致。 */
    private static final Map<String, Object> AGGREGATION_CONTRACT = Map.of(
            "denominator", "all_required_cases",
            "coverage_requirement", "all_required_cases_decided",
            "classification_algorithm", "quality_conclusion_then_typed_score_deltas",
            "direction_semantics", "per_evaluator_frozen_direction",
            "category_ordering", "frozen_normalization_mapping_only",
            "text_handling", "diagnostic_only_no_numeric_delta",
            "unknown_handling", "blocks_formal_comparison");

    private ManifestBuilder() {
    }

    public static String measurementDigest(List<EvaluatorBinding> bindings) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("schema_version", MANIFEST_SCHEMA_VERSION);
        payload.put("bindings", bindings.stream().map(EvaluatorBinding::measurementDigest).toList());
        return PythonJson.digestRaw(payload);
    }

    public static String aggregationDigest() {
        return PythonJson.digestRaw(AGGREGATION_CONTRACT);
    }

    public static Map<String, Object> build(
            DatasetSnapshot snapshot,
            Map<String, Object> agentBlock,
            List<EvaluatorBinding> bindings,
            QualityPolicy policy,
            Map<String, Object> runner,
            Map<String, Object> langfuseConnection,
            String environment,
            Map<String, Object> executionPolicy) {

        String measurementDigest = measurementDigest(bindings);

        Map<String, Object> comparison = new LinkedHashMap<>();
        comparison.put("environment", environment);
        comparison.put("baseline_snapshot_id", null);
        comparison.put("baseline_binding_revision", null);
        comparison.put("baseline_resolution", "none");
        comparison.put("comparison_policy_version", COMPARISON_POLICY_VERSION);

        Map<String, Object> contractDigests = new LinkedHashMap<>();
        contractDigests.put("schema_version", COMPARISON_CONTRACT_SCHEMA_VERSION);
        contractDigests.put(
                "measurement", Map.of("digest", measurementDigest, "version", MANIFEST_SCHEMA_VERSION));
        contractDigests.put(
                "quality_policy",
                Map.of("digest", policy.policyDigest(), "version", policy.policyId() + "@" + policy.version()));
        contractDigests.put(
                "aggregation_comparison",
                Map.of("digest", aggregationDigest(), "version", COMPARISON_POLICY_VERSION));

        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("schema_version", MANIFEST_SCHEMA_VERSION);
        manifest.put("dataset", datasetBlock(snapshot));
        manifest.put("langfuse_connection", langfuseConnection);
        manifest.put("comparison", comparison);
        manifest.put("agent", agentBlock);
        manifest.put("evaluators", bindings.stream().map(EvaluatorBinding::toPayload).toList());
        manifest.put("quality_policy", policy.toPayload());
        manifest.put("measurement_digest", measurementDigest);
        manifest.put("runner", runner);
        manifest.put("execution_policy", executionPolicy);
        manifest.put("contract_digests", contractDigests);
        return manifest;
    }

    /** Dataset 块：bridge 的快照字段 + `source`，与 Python resolved_snapshot 结构一致。 */
    public static Map<String, Object> datasetBlock(DatasetSnapshot snapshot) {
        Map<String, Object> dataset = new LinkedHashMap<>();
        dataset.put("source", "langfuse");
        dataset.put("dataset_name", snapshot.datasetName());
        dataset.put("dataset_id", snapshot.datasetId());
        dataset.put("dataset_version", snapshot.datasetVersion());
        dataset.put("snapshot_digest", snapshot.snapshotDigest());
        dataset.put("items_count", snapshot.itemsCount());
        dataset.put("items", snapshot.items().stream()
                .map(item -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", item.id());
                    row.put("input", item.input());
                    row.put("expected_output", item.expectedOutput());
                    row.put("metadata", item.metadata());
                    return row;
                })
                .toList());
        return dataset;
    }
}
