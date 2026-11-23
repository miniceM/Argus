package com.argus.bridge;

/**
 * 桥接层返回的稳定错误。code 直接来自桥接层的 error.code，
 * message 只用于人读，绝不承载凭据或上游响应原文。
 */
public class BridgeException extends RuntimeException {

    private final String code;
    private final int upstreamStatus;

    public BridgeException(String code, String message, int upstreamStatus) {
        super(message);
        this.code = code;
        this.upstreamStatus = upstreamStatus;
    }

    public String code() {
        return code;
    }

    public int upstreamStatus() {
        return upstreamStatus;
    }
}
