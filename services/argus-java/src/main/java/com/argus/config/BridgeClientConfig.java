package com.argus.config;

import java.net.http.HttpClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * 桥接客户端专用的 RestClient。
 *
 * <p>单独成 Bean 而不是在客户端内部 build，测试才能绑定 MockRestServiceServer
 * 验证请求形状，无需真的发网络请求。
 */
@Configuration
public class BridgeClientConfig {

    @Bean
    public RestClient langfuseBridgeRestClient(BridgeProperties properties, RestClient.Builder builder) {
        // 固定 HTTP/1.1：JDK 对明文地址默认尝试 h2c，uvicorn 会判成非法请求（400）。
        // 与 AgentInvoker 同一条坑，见 task/smoke-fullchain.md。
        HttpClient http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(properties.timeout())
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(properties.timeout());
        return builder.baseUrl(properties.baseUrl()).requestFactory(factory).build();
    }
}
