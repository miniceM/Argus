package com.argus.bridge.model;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 托管 Score 候选。verified=false 表示该 Rule 尚未产生过真实 EVAL Score，
 * scoreName 需人工填写；候选本身不构成采纳资格。
 */
public record ScoreCandidate(
        @JsonProperty("rule_id") String ruleId,
        @JsonProperty("evaluator_id") String evaluatorId,
        @JsonProperty("evaluator_name") String evaluatorName,
        @JsonProperty("evaluator_type") String evaluatorType,
        @JsonProperty("data_type") String dataType,
        @JsonProperty("score_name") String scoreName,
        @JsonProperty("verified") boolean verified,
        @JsonProperty("enabled") boolean enabled,
        @JsonProperty("sampling") double sampling) {
}
