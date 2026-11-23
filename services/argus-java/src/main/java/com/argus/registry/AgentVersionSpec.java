package com.argus.registry;

import com.argus.canonical.PythonJson;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一个已通过校验的 AgentVersion 执行规格。
 *
 * <p>字段集合与 Python 侧 {@code AgentVersionSpecValidator} 对齐；{@link #digestInput()}
 * 只挑选参与 {@code spec_digest} 的键，口径见 {@code registry.py::compute_spec_digest}。
 *
 * <p>为什么单独抽出来：指纹是"同一份配置"的唯一证据。只要字段进入/退出摘要集合，
 * 或类型变化（30 与 30.0），历史版本就会被判成"变了"。因此这里固定类型：
 * {@code timeoutSeconds} 必须是 double，与 Pydantic 的 {@code float} 一致。
 */
public record AgentVersionSpec(
        String endpoint,
        String protocol,
        String method,
        Map<String, String> requestMapping,
        Map<String, Object> usageCostMapping,
        Map<String, Object> requestSchema,
        Map<String, Object> responseSchema,
        String credentialRef,
        String credentialId,
        Map<String, Object> httpAuth,
        List<Map<String, Object>> httpHeaders,
        Map<String, Object> responseMapping,
        double timeoutSeconds,
        int maxRetries,
        int rateLimitPerMinute,
        int maxConcurrency,
        String tracePropagation,
        boolean idempotent,
        String artifactRef,
        String environment) {

    /** 参与 {@code spec_digest} 的键集合；与 Python 侧列表逐项对应。 */
    public String specDigest() {
        Map<String, Object> payload = new LinkedHashMap<>();
        put(payload, "artifact_ref", artifactRef);
        put(payload, "credential_ref", credentialRef);
        put(payload, "credential_id", credentialId);
        put(payload, "endpoint", endpoint);
        put(payload, "environment", environment);
        put(payload, "is_idempotent", idempotent);
        put(payload, "max_concurrency", maxConcurrency);
        put(payload, "max_retries", maxRetries);
        put(payload, "method", method);
        put(payload, "protocol", protocol);
        put(payload, "rate_limit_per_minute", rateLimitPerMinute);
        // request_mapping 的默认空对象在 Python model_dump 中不参与"空值剔除"，因此恒定包含。
        payload.put("request_mapping", requestMapping == null ? Map.of() : requestMapping);
        put(payload, "usage_cost_mapping", usageCostMapping);
        put(payload, "request_schema", requestSchema);
        put(payload, "response_schema", responseSchema);
        put(payload, "timeout_seconds", timeoutSeconds);
        put(payload, "trace_propagation", tracePropagation);
        putIfNotEmpty(payload, "http_auth", httpAuth);
        putIfNotEmpty(payload, "http_headers", httpHeaders);
        putIfNotEmpty(payload, "response_mapping", responseMapping);
        return PythonJson.sha256Hex(payload);
    }

    /** 落库用的完整规格（不含摘要，摘要单独存一列便于建索引）。 */
    public Map<String, Object> toStoragePayload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("endpoint", endpoint);
        payload.put("protocol", protocol);
        payload.put("method", method);
        payload.put("request_mapping", requestMapping);
        payload.put("usage_cost_mapping", usageCostMapping);
        payload.put("request_schema", requestSchema);
        payload.put("response_schema", responseSchema);
        payload.put("credential_ref", credentialRef);
        payload.put("credential_id", credentialId);
        payload.put("http_auth", httpAuth);
        payload.put("http_headers", httpHeaders);
        payload.put("response_mapping", responseMapping);
        payload.put("timeout_seconds", timeoutSeconds);
        payload.put("max_retries", maxRetries);
        payload.put("rate_limit_per_minute", rateLimitPerMinute);
        payload.put("max_concurrency", maxConcurrency);
        payload.put("trace_propagation", tracePropagation);
        payload.put("is_idempotent", idempotent);
        payload.put("artifact_ref", artifactRef);
        payload.put("environment", environment);
        return payload;
    }

    private static void put(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    private static void putIfNotEmpty(Map<String, Object> target, String key, Object value) {
        if (value == null) {
            return;
        }
        if (value instanceof Map<?, ?> map && map.isEmpty()) {
            return;
        }
        if (value instanceof List<?> list && list.isEmpty()) {
            return;
        }
        target.put(key, value);
    }
}
