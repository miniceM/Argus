package com.argus.registry.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.OffsetDateTime;

/** Agent 列表项。version_count 由查询时聚合，避免前端再发一轮请求。 */
public record AgentView(
        @JsonProperty("id") String id,
        @JsonProperty("name") String name,
        @JsonProperty("description") String description,
        @JsonProperty("status") String status,
        @JsonProperty("version_count") int versionCount,
        @JsonProperty("created_at") OffsetDateTime createdAt) {
}
