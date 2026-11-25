package com.argus.demo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 最小 Demo：Java 调 LLM，并用 OTel 把 trace 报给 Langfuse。
 *
 * <p>只引 OpenTelemetry SDK，不引 Langfuse SDK —— 与仓库的硬边界一致：
 * 业务 Agent 不依赖评估 SDK，Langfuse 只经由 OTel 报文（本地走 Bridge）到达。
 */
@SpringBootApplication
public class DemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(DemoApplication.class, args);
    }
}
