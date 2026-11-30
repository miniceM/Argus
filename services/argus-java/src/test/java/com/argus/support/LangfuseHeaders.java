package com.argus.support;

import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * 测试统一注入"每轮绑定的 Langfuse 凭据"。
 *
 * <p>创建 Launch 现在必须带凭据（A 不再读环境配置），否则 400。
 * 测试里用固定假值即可——Bridge 在单测中被 mock，不会真的出网。
 */
public final class LangfuseHeaders {

    public static final String BASE_URL = "https://lf.test";
    public static final String PUBLIC_KEY = "pk-test";
    public static final String SECRET_KEY = "sk-test";
    public static final String PROJECT_ID = "proj-test";

    private LangfuseHeaders() {
    }

    public static MockHttpServletRequestBuilder apply(MockHttpServletRequestBuilder builder) {
        return builder.header("X-Langfuse-Base-Url", BASE_URL)
                .header("X-Langfuse-Public-Key", PUBLIC_KEY)
                .header("X-Langfuse-Secret-Key", SECRET_KEY)
                .header("X-Langfuse-Project-Id", PROJECT_ID);
    }
}
