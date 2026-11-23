package com.argus.registry.model;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 注册 Agent。id 可选：缺省时由 name 生成 slug。 */
public record CreateAgentRequest(
        @JsonProperty("id") String id,
        @JsonProperty("name") String name,
        @JsonProperty("description") String description) {
}
