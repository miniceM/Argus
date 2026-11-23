package com.argus.evaluation;

import com.argus.canonical.PythonJson;
import java.util.List;
import java.util.Map;

/**
 * 一个内置 Evaluator 版本的测量语义。
 *
 * <p>字段来自 `evaluator-catalog.json`（由 `scripts/export_measurement_fixtures.py`
 * 从真实 Python 模块导出），{@link #contentDigest()} 在加载时被重新计算并与目录中的值比对：
 * 任何字段或转义口径漂移都会在启动阶段暴露，而不是等到跑完评测才发现"分数对不上"。
 *
 * <p>注意：这里是**测量语义**（what is measured），不含阈值/方向/关键标记的判定逻辑；
 * 判定属于 {@code QualityPolicy}。
 */
public record EvaluatorDefinition(
        String id,
        String name,
        String displayDescription,
        boolean defaultSelected,
        String version,
        String resultType,
        String scope,
        double threshold,
        String direction,
        boolean critical,
        String implementationRef,
        String executorType,
        Map<String, Object> inputContract,
        Map<String, Object> outputContract,
        Map<String, Object> paramSchema,
        List<String> categoryValues,
        List<String> orderedCategoryValues,
        Map<String, Object> measurementPayload,
        String contentDigest) {

    /** 重算摘要（不带 `sha256:` 前缀，与 Python {@code content_digest} 一致）。 */
    public String computeContentDigest() {
        return PythonJson.sha256HexRaw(measurementPayload);
    }

    public String definitionDigest() {
        return "sha256:" + contentDigest;
    }
}
