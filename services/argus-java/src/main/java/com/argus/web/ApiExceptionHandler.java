package com.argus.web;

import com.argus.bridge.BridgeException;
import com.argus.common.ApiException;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

/**
 * 统一错误信封：{@code {"error":{"code":"...","message":"..."}}}。
 *
 * <p>刻意把 "请求体不是合法 JSON" 单列成 {@code INVALID_JSON}：这是最容易发生的
 * 输入错误（多一个分号、多一个逗号），如果被通用 500 或"凭据非法"之类的文案盖住，
 * 排障会绕很远。
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, Object>> onApiError(ApiException ex) {
        return ResponseEntity.status(ex.status()).body(envelope(ex.code(), ex.getMessage()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> onUnreadable(HttpMessageNotReadableException ex) {
        return ResponseEntity.status(400).body(envelope("INVALID_JSON", "请求体不是合法 JSON，或字段类型不匹配"));
    }

    @ExceptionHandler(BridgeException.class)
    public ResponseEntity<Map<String, Object>> onBridgeError(BridgeException ex) {
        int status = ex.upstreamStatus() >= 400 && ex.upstreamStatus() <= 599 ? ex.upstreamStatus() : 502;
        return ResponseEntity.status(status).body(envelope(ex.code(), ex.getMessage()));
    }

    @ExceptionHandler(ResourceAccessException.class)
    public ResponseEntity<Map<String, Object>> onBridgeUnreachable(ResourceAccessException ex) {
        return ResponseEntity.status(502).body(envelope("BRIDGE_UNREACHABLE", "无法连接 langfuse-bridge"));
    }

    @ExceptionHandler(RestClientException.class)
    public ResponseEntity<Map<String, Object>> onClientError(RestClientException ex) {
        return ResponseEntity.status(502).body(envelope("BRIDGE_ERROR", "调用 langfuse-bridge 失败"));
    }

    private Map<String, Object> envelope(String code, String message) {
        return Map.of("error", Map.of("code", code, "message", message));
    }
}
