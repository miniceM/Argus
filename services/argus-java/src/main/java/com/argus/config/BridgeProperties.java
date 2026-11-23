package com.argus.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 桥接服务连接参数。base-url 指向 langfuse-bridge，而不是 Langfuse 本身。
 */
@ConfigurationProperties(prefix = "argus.bridge")
public record BridgeProperties(String baseUrl, Duration timeout) {

    public BridgeProperties {
        baseUrl = (baseUrl == null || baseUrl.isBlank()) ? "http://localhost:8099" : baseUrl.strip();
        timeout = (timeout == null || timeout.isZero() || timeout.isNegative()) ? Duration.ofSeconds(10) : timeout;
    }
}
