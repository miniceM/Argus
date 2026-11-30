package com.argus.registry.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.OffsetDateTime;

/**
 * Agent 列表项。version_count 由查询时聚合，避免前端再发一轮请求。
 *
 * <p>`langfuse_bound` 表示是否已绑定 Langfuse：绑定存在 Agent 上，之后每一轮评测复用它；
 * `langfuse_base_url` / `langfuse_project_id` 是标识（非密钥），仅用于展示与拼深链。
 */
public record AgentView(
        @JsonProperty("id") String id,
        @JsonProperty("name") String name,
        @JsonProperty("description") String description,
        @JsonProperty("status") String status,
        @JsonProperty("version_count") int versionCount,
        @JsonProperty("created_at") OffsetDateTime createdAt,
        @JsonProperty("langfuse_bound") boolean langfuseBound,
        @JsonProperty("langfuse_base_url") String langfuseBaseUrl,
        @JsonProperty("langfuse_project_id") String langfuseProjectId) {
}
