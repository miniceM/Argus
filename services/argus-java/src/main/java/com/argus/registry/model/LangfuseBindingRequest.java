package com.argus.registry.model;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Agent 级 Langfuse 绑定载荷。
 *
 * <p>明文只在请求中出现：服务端用 AES-GCM 加密后落库，响应里永不回显 pk/sk。
 * 三项（base_url / public_key / secret_key）必须同时提供；project_id 可选。
 */
public record LangfuseBindingRequest(
        @JsonProperty("base_url") String baseUrl,
        @JsonProperty("public_key") String publicKey,
        @JsonProperty("secret_key") String secretKey,
        @JsonProperty("project_id") String projectId) {
}
