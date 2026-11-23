package com.argus.evaluation;

/**
 * 一次评测的 typed 结果。
 *
 * <p>为什么不用裸数字：布尔、分类、文本结果都必须保留原类型，
 * 否则"没回答"会被 0 分掩盖、"resolved" 会被当成字符串比较错误。
 * 归一化成数值只允许发生在有明确规则的绑定里（见 `EvaluatorBinding.normalizationRule`）。
 */
public record TypedEvaluationResult(
        String evaluatorId,
        Object value,
        String dataType,
        String comment) {

    public static final String NUMERIC = "NUMERIC";
    public static final String BOOLEAN = "BOOLEAN";
    public static final String CATEGORICAL = "CATEGORICAL";
    public static final String TEXT = "TEXT";

    public static TypedEvaluationResult numeric(String id, double value, String comment) {
        return new TypedEvaluationResult(id, value, NUMERIC, comment);
    }

    public static TypedEvaluationResult bool(String id, boolean value, String comment) {
        return new TypedEvaluationResult(id, value, BOOLEAN, comment);
    }

    public static TypedEvaluationResult categorical(String id, String value, String comment) {
        return new TypedEvaluationResult(id, value, CATEGORICAL, comment);
    }

    public static TypedEvaluationResult text(String id, String value, String comment) {
        return new TypedEvaluationResult(id, value, TEXT, comment);
    }
}
