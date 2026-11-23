package com.argus.registry.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;

/**
 * 新建 AgentVersion 的请求体。
 *
 * <p>字段名与现有 `/api/v1/agent-versions` 保持 snake_case 对齐，避免两套 API
 * 在同一份调用脚本里出现命名分歧。
 */
public record CreateAgentVersionRequest(
        @JsonProperty("version") String version,
        @JsonProperty("endpoint") String endpoint,
        @JsonProperty("protocol") String protocol,
        @JsonProperty("method") String method,
        @JsonProperty("request_mapping") Map<String, String> requestMapping,
        @JsonProperty("usage_cost_mapping") Map<String, Object> usageCostMapping,
        @JsonProperty("request_schema") Map<String, Object> requestSchema,
        @JsonProperty("response_schema") Map<String, Object> responseSchema,
        @JsonProperty("credential_ref") String credentialRef,
        @JsonProperty("credential_id") String credentialId,
        @JsonProperty("http_auth") Map<String, Object> httpAuth,
        @JsonProperty("http_headers") List<Map<String, Object>> httpHeaders,
        @JsonProperty("response_mapping") Map<String, Object> responseMapping,
        @JsonProperty("timeout_seconds") Double timeoutSeconds,
        @JsonProperty("max_retries") Integer maxRetries,
        @JsonProperty("rate_limit_per_minute") Integer rateLimitPerMinute,
        @JsonProperty("max_concurrency") Integer maxConcurrency,
        @JsonProperty("trace_propagation") String tracePropagation,
        @JsonProperty("is_idempotent") Boolean idempotent,
        @JsonProperty("artifact_ref") String artifactRef,
        @JsonProperty("environment") String environment) {
}
