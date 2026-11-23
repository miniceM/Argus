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
        HttpClient http = HttpClient.newBuilder().connectTimeout(properties.timeout()).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(properties.timeout());
        return builder.baseUrl(properties.baseUrl()).requestFactory(factory).build();
    }
}
