package com.argus.bridge.model;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 桥接层对 Langfuse 连接的自检结果。 */
public record ConnectionView(
        @JsonProperty("verified") boolean verified,
        @JsonProperty("project_id") String projectId,
        @JsonProperty("base_url") String baseUrl,
        @JsonProperty("checked_at") String checkedAt) {
}
