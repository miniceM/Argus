package com.argus.common;

/**
 * 可安全外露的业务异常。
 *
 * <p>{@code code} 是稳定契约（前端与调用脚本按它分支），{@code message} 只供人读。
 * 严禁把内部堆栈、SQL 片段或凭据拼进 message。
 */
public class ApiException extends RuntimeException {

    private final int status;
    private final String code;

    public ApiException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public static ApiException badRequest(String code, String message) {
        return new ApiException(400, code, message);
    }

    public static ApiException notFound(String code, String message) {
        return new ApiException(404, code, message);
    }

    public static ApiException conflict(String code, String message) {
        return new ApiException(409, code, message);
    }
}
