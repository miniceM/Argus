package com.argus.registry.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.OffsetDateTime;
import java.util.Map;

/**
 * AgentVersion 视图。
 *
 * <p>列表返回 {@code spec = null}（省流量），详情返回完整规格 —— 用户排障时需要
 * 看到"到底冻结了什么"，而不是只看摘要。
 */
public record AgentVersionView(
        @JsonProperty("id") String id,
        @JsonProperty("agent_id") String agentId,
        @JsonProperty("version") String version,
        @JsonProperty("spec_digest") String specDigest,
        @JsonProperty("endpoint") String endpoint,
        @JsonProperty("environment") String environment,
        @JsonProperty("credential_id") String credentialId,
        @JsonProperty("created_at") OffsetDateTime createdAt,
        @JsonProperty("spec") Map<String, Object> spec) {

    public AgentVersionView withoutSpec() {
        return new AgentVersionView(
                id, agentId, version, specDigest, endpoint, environment, credentialId, createdAt, null);
    }
}
