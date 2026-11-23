package com.argus.bridge.model;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Bridge 自身健康：configured 表示 Bridge 进程是否已配置环境凭据。 */
public record BridgeHealth(
        @JsonProperty("status") String status,
        @JsonProperty("bridge_version") String bridgeVersion,
        @JsonProperty("configured") boolean configured) {
}
