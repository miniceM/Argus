package com.argus.evaluation;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一条判定规则：引用一个冻结的评测指标，并声明"怎么判"。
 *
 * <p>阈值、运算符、是否必要、是否关键只存在于这里，绝不写进测量定义——
 * 否则"收紧阈值"会被误判成"测量口径变了"。
 */
public record QualityRule(
        String evaluatorId,
        String operator,
        Double threshold,
        Object expectedValue,
        String resultType,
        boolean required,
        boolean critical,
        String unknownHandling,
        String note) {

    public Map<String, Object> payload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("evaluator_id", evaluatorId);
        payload.put("operator", operator);
        payload.put("threshold", threshold);
        payload.put("expected_value", expectedValue);
        payload.put("result_type", resultType);
        payload.put("required", required);
        payload.put("critical", critical);
        payload.put("unknown_handling", unknownHandling);
        payload.put("note", note);
        return payload;
    }

    /** 从冻结 Manifest 的 `quality_policy.rules[]` 还原规则（只读，用于判定）。 */
    public static QualityRule fromMap(Map<String, Object> row) {
        Object threshold = row.get("threshold");
        return new QualityRule(
                String.valueOf(row.get("evaluator_id")),
                row.get("operator") == null ? null : String.valueOf(row.get("operator")),
                threshold instanceof Number number ? number.doubleValue() : null,
                row.get("expected_value"),
                row.get("result_type") == null ? "numeric" : String.valueOf(row.get("result_type")),
                row.get("required") == null || Boolean.TRUE.equals(row.get("required")),
                Boolean.TRUE.equals(row.get("critical")),
                row.get("unknown_handling") == null
                        ? QualityPolicy.UNKNOWN_HANDLING_BLOCKS_RELEASE
                        : String.valueOf(row.get("unknown_handling")),
                row.get("note") == null ? null : String.valueOf(row.get("note")));
    }

    public static QualityRule numeric(String evaluatorId, String operator, double threshold) {
        return new QualityRule(
                evaluatorId, operator, threshold, null, "numeric", true, false,
                QualityPolicy.UNKNOWN_HANDLING_BLOCKS_RELEASE, null);
    }

    public static QualityRule diagnostic(String evaluatorId, String resultType) {
        return new QualityRule(
                evaluatorId, null, null, null, resultType, false, false,
                QualityPolicy.UNKNOWN_HANDLING_BLOCKS_RELEASE, null);
    }
}
