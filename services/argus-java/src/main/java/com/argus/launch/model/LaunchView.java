package com.argus.launch.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.OffsetDateTime;
import java.util.Map;

/**
 * Launch 视图。
 *
 * <p>列表不返回完整 Manifest（它很大，且只在排障/审计时需要）；详情返回全部冻结内容
 * 与三维契约摘要，方便直接看出"哪个维度变了"。
 */
public record LaunchView(
        @JsonProperty("id") String id,
        @JsonProperty("name") String name,
        @JsonProperty("status") String status,
        @JsonProperty("quality_conclusion") String qualityConclusion,
        @JsonProperty("agent_id") String agentId,
        @JsonProperty("agent_version") String agentVersion,
        @JsonProperty("dataset_name") String datasetName,
        @JsonProperty("dataset_version") String datasetVersion,
        @JsonProperty("dataset_id") String datasetId,
        @JsonProperty("snapshot_digest") String snapshotDigest,
        @JsonProperty("environment") String environment,
        @JsonProperty("manifest_digest") String manifestDigest,
        @JsonProperty("measurement_digest") String measurementDigest,
        @JsonProperty("quality_policy_digest") String qualityPolicyDigest,
        @JsonProperty("aggregation_digest") String aggregationDigest,
        @JsonProperty("created_at") OffsetDateTime createdAt,
        @JsonProperty("manifest") Map<String, Object> manifest) {

    public LaunchView summary() {
        return new LaunchView(
                id, name, status, qualityConclusion, agentId, agentVersion, datasetName, datasetVersion,
                datasetId, snapshotDigest, environment, manifestDigest, measurementDigest,
                qualityPolicyDigest, aggregationDigest, createdAt, null);
    }
}
