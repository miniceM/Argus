package com.argus.bridge.model;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 单条 Score。dataType 保持 Langfuse 原样大写，不接受隐式转换。 */
public record ScoreRow(
        @JsonProperty("score_id") String scoreId,
        @JsonProperty("name") String name,
        @JsonProperty("data_type") String dataType,
        @JsonProperty("value") Object value,
        @JsonProperty("source") String source,
        @JsonProperty("trace_id") String traceId,
        @JsonProperty("observation_id") String observationId,
        @JsonProperty("comment") String comment,
        @JsonProperty("evaluation_rule_id") String evaluationRuleId,
        @JsonProperty("evaluator_id") String evaluatorId,
        @JsonProperty("evaluator_version_id") String evaluatorVersionId) {
}
