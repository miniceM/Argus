package com.argus.launch.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/** 新建 Launch 的请求体。 */
public record CreateLaunchRequest(
        @JsonProperty("name") String name,
        @JsonProperty("agent_id") String agentId,
        @JsonProperty("agent_version") String agentVersion,
        @JsonProperty("dataset_name") String datasetName,
        @JsonProperty("dataset_version") String datasetVersion,
        @JsonProperty("environment") String environment,
        @JsonProperty("evaluator_ids") List<String> evaluatorIds,
        @JsonProperty("managed_scores") List<ManagedScoreRequest> managedScores,
        @JsonProperty("quality_policy") QualityPolicyRequest qualityPolicy,
        @JsonProperty("idempotency_key") String idempotencyKey,
        @JsonProperty("max_concurrency") Integer maxConcurrency) {

    /**
     * 托管评分绑定：Argus 不执行它，只从 Langfuse 读 Rule 产出的 EVAL Score 并采纳为证据。
     *
     * <p>`rule_id` 用于防串：只采纳该 Rule 自己产生的分数，同名但来源不同的分数不算。
     * `result_type` 决定怎么落库（numeric / boolean / categorical）；类型不符时留作缺证据，
     * 不硬转成 0。
     */
    public record ManagedScoreRequest(
            @JsonProperty("evaluator_id") String evaluatorId,
            @JsonProperty("score_name") String scoreName,
            @JsonProperty("rule_id") String ruleId,
            @JsonProperty("result_type") String resultType,
            @JsonProperty("threshold") Double threshold,
            @JsonProperty("operator") String operator,
            @JsonProperty("direction") String direction,
            @JsonProperty("critical") Boolean critical) {
    }

    /** 自定义质量策略；不提供则按所选指标生成默认策略。 */
    public record QualityPolicyRequest(
            @JsonProperty("policy_id") String policyId,
            @JsonProperty("version") String version,
            @JsonProperty("description") String description,
            @JsonProperty("rules") List<QualityRuleRequest> rules) {
    }

    public record QualityRuleRequest(
            @JsonProperty("evaluator_id") String evaluatorId,
            @JsonProperty("operator") String operator,
            @JsonProperty("threshold") Double threshold,
            @JsonProperty("expected_value") Object expectedValue,
            @JsonProperty("result_type") String resultType,
            @JsonProperty("required") Boolean required,
            @JsonProperty("critical") Boolean critical,
            @JsonProperty("note") String note) {
    }
}
