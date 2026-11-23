package com.argus;

import com.argus.config.BridgeProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Argus 控制面（Java 21）。
 *
 * <p>本模块承载评测业务逻辑；与 Langfuse 的所有交互都经由 langfuse-bridge（Python）
 * 暴露的 HTTP 接口完成，不在 JVM 内引入 Langfuse SDK。
 */
@SpringBootApplication
@EnableConfigurationProperties(BridgeProperties.class)
@EnableScheduling
public class ArgusApplication {

    public static void main(String[] args) {
        SpringApplication.run(ArgusApplication.class, args);
    }
}
