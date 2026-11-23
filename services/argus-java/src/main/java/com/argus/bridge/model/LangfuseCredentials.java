package com.argus.bridge.model;

/**
 * 一次调用使用的 Langfuse 连接凭据。
 *
 * <p>按 2026-11-23 决策：由 Java 侧持有并解密，随请求传给 Bridge；
 * Bridge 不持久化、不回显。该对象只在请求生命周期内存在，禁止写入日志。
 */
public record LangfuseCredentials(String baseUrl, String publicKey, String secretKey, String projectId) {
}
