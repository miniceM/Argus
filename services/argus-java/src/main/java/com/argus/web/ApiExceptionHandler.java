package com.argus.web;

import com.argus.bridge.BridgeException;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

/**
 * 把桥接错误原样投影为 HTTP，保持 code 稳定、不泄漏上游细节。
 *
 * <p>三类失败必须分开表达：
 * <ul>
 *   <li>桥接返回了结构化错误 → 原样透出 code 与状态码；</li>
 *   <li>桥接不可达（连接失败/超时）→ 502 BRIDGE_UNREACHABLE；</li>
 *   <li>其他 RestClient 异常 → 502 BRIDGE_ERROR。</li>
 * </ul>
 */
@RestControllerAdvice
public class ApiExceptionHandler {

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
