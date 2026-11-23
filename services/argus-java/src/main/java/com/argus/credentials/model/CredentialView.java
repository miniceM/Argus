package com.argus.credentials.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.OffsetDateTime;

/**
 * 凭据的对外视图。刻意**不含** secret / ciphertext / nonce：
 * 一旦把密文暴露给前端，加密就退化成混淆。
 */
public record CredentialView(
        @JsonProperty("id") String id,
        @JsonProperty("name") String name,
        @JsonProperty("kind") String kind,
        @JsonProperty("hint") String hint,
        @JsonProperty("status") String status,
        @JsonProperty("created_at") OffsetDateTime createdAt) {
}
