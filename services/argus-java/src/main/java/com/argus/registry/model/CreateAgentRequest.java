package com.argus.registry.model;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 注册 Agent。id 可选：缺省时由 name 生成 slug。
 *
 * <p>`langfuse` 可选：给了就在创建时完成绑定，之后该 Agent 的所有评测都复用它，
 * 不必每轮再传一次凭据。也可以在注册后用
 * `PUT /api/v1/agents/{id}/langfuse` 绑定或换绑。
 */
public record CreateAgentRequest(
        @JsonProperty("id") String id,
        @JsonProperty("name") String name,
        @JsonProperty("description") String description,
        @JsonProperty("langfuse") LangfuseBindingRequest langfuse) {
}
