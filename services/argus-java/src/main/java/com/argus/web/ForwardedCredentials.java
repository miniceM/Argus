package com.argus.web;

import com.argus.bridge.BridgeException;
import com.argus.bridge.model.LangfuseCredentials;

/**
 * 从入站请求头读取需要转发给 Bridge 的凭据。
 *
 * <p>三个头都缺 → 返回 null（调用方决定是否允许"不绑定"）；
 * 只提供部分 → 明确 400，不猜测也不回退，避免把请求发到错误项目。
 *
 * <p>常规路径不是这里：Langfuse 绑定在 Agent 上，评测与后台同步都用 Agent/Launch 的加密快照。
 * 这个入口服务于"注册 Agent 时顺手绑定"与"未绑定 Agent 的脚本兜底"。
 */
record ForwardedCredentials(LangfuseCredentials credentials) {

    static ForwardedCredentials from(String baseUrl, String publicKey, String secretKey, String projectId) {
        boolean anyPresent = hasText(baseUrl) || hasText(publicKey) || hasText(secretKey);
        if (!anyPresent) {
            return new ForwardedCredentials(null);
        }
        if (!hasText(baseUrl) || !hasText(publicKey) || !hasText(secretKey)) {
            throw new BridgeException(
                    "INVALID_CREDENTIAL_HEADERS",
                    "X-Langfuse-Base-Url / Public-Key / Secret-Key 必须同时提供",
                    400);
        }
        return new ForwardedCredentials(new LangfuseCredentials(
                baseUrl.strip(),
                publicKey.strip(),
                secretKey.strip(),
                hasText(projectId) ? projectId.strip() : null));
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
