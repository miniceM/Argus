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
