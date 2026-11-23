package com.argus.credentials.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Map;

/** 新建凭据。secret 结构随 kind 变化，由服务层按 kind 校验。 */
public record CreateCredentialRequest(
        @JsonProperty("name") String name,
        @JsonProperty("kind") String kind,
        @JsonProperty("secret") Map<String, Object> secret) {
}
