package com.argus.canonical;

import static org.assertj.core.api.Assertions.assertThat;

import com.argus.registry.AgentSpecFactory;
import com.argus.registry.AgentVersionSpec;
import com.argus.registry.model.CreateAgentVersionRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 摘要口径对拍。
 *
 * <p>期望值不是手算的，而是从仓库里的<b>真实</b> Python 函数取值：
 * 用 AST 抽取 {@code services/eval-runner/app/registry.py::compute_spec_digest} 后
 * 直接对同一份 payload 运行。重算方式见 {@code scripts/check_spec_digest_parity.py}。
 *
 * <p>只要有一处字节不同（键序、空格、非 ASCII 转义、30 与 30.0），这里就会红。
 */
class PythonJsonTest {

    @Test
    @DisplayName("非 ASCII 与控制字符按 Python ensure_ascii 规则转义")
    void escapesLikePython() {
        Map<String, Object> payload = Map.of("request_mapping", Map.of("query", "客户"));

        assertThat(PythonJson.canonical(payload))
                .isEqualTo("{\"request_mapping\":{\"query\":\"\\u5ba2\\u6237\"}}");
        assertThat(PythonJson.canonical("a\"b\\c\n")).isEqualTo("\"a\\\"b\\\\c\\n\"");
    }

    @Test
    @DisplayName("键按码点升序，且不输出空白")
    void sortsKeys() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("b", 2);
        payload.put("a", 1);
        payload.put("C", 3);

        assertThat(PythonJson.canonical(payload)).isEqualTo("{\"C\":3,\"a\":1,\"b\":2}");
    }

    @Test
    @DisplayName("最小规格的 spec_digest 与 Python 一致")
    void minimalSpecDigestMatchesPython() {
        assertThat(spec(minimalRequest()).specDigest())
                .isEqualTo("2feabe9d446ea406d203545f3947d84fe004a7e2824ea81172ab59e906813c3c");
    }

    @Test
    @DisplayName("带自定义 Header 的 spec_digest 与 Python 一致")
    void headerSpecDigestMatchesPython() {
        CreateAgentVersionRequest request = minimalRequest();
        CreateAgentVersionRequest withHeaders = new CreateAgentVersionRequest(
                request.version(),
                request.endpoint(),
                request.protocol(),
                request.method(),
                request.requestMapping(),
                null,
                null,
                null,
                null,
                null,
                null,
                List.of(Map.of("name", "X-Tenant", "value", "acme")),
                null,
                request.timeoutSeconds(),
                request.maxRetries(),
                request.rateLimitPerMinute(),
                request.maxConcurrency(),
                request.tracePropagation(),
                request.idempotent(),
                null,
                request.environment());

        assertThat(spec(withHeaders).specDigest())
                .isEqualTo("d847f4b18aebc4b390559bc0017a371c9f7e929f3c96f5d3e7050584953c0141");
    }

    @Test
    @DisplayName("绑定凭据时 http_auth 只保留非默认字段，摘要与 Python 一致")
    void credentialSpecDigestMatchesPython() {
        CreateAgentVersionRequest request = minimalRequest();
        CreateAgentVersionRequest withAuth = new CreateAgentVersionRequest(
                request.version(),
                request.endpoint(),
                request.protocol(),
                request.method(),
                request.requestMapping(),
                null,
                null,
                null,
                null,
                "cred_1",
                Map.of("scheme", "bearer"),
                null,
                null,
                request.timeoutSeconds(),
                request.maxRetries(),
                request.rateLimitPerMinute(),
                request.maxConcurrency(),
                request.tracePropagation(),
                request.idempotent(),
                null,
                request.environment());

        assertThat(spec(withAuth).specDigest())
                .isEqualTo("de0158e24dbc690c9b14d30eaba26131a4d69769e59cde65fc6ca3e07bca54ee");
    }

    @Test
    @DisplayName("中文映射值不影响口径（转义后再摘要）")
    void unicodeSpecDigestMatchesPython() {
        CreateAgentVersionRequest request = minimalRequest();
        CreateAgentVersionRequest unicode = new CreateAgentVersionRequest(
                request.version(),
                request.endpoint(),
                request.protocol(),
                request.method(),
                Map.of("query", "客户 咨询", "note", "a\"b\\c"),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                request.timeoutSeconds(),
                request.maxRetries(),
                request.rateLimitPerMinute(),
                request.maxConcurrency(),
                request.tracePropagation(),
                request.idempotent(),
                null,
                request.environment());

        assertThat(spec(unicode).specDigest())
                .isEqualTo("334b9cd8ace15600543a0822d686772ef302af1f69a74642effd173e950e60da");
    }

    private AgentVersionSpec spec(CreateAgentVersionRequest request) {
        return AgentSpecFactory.from(request);
    }

    private CreateAgentVersionRequest minimalRequest() {
        return new CreateAgentVersionRequest(
                "v1",
                "http://demo-agent-v1:8080/invoke",
                "HTTP_JSON",
                "POST",
                Map.of("messages", "input.messages", "customer_id", "input.customer_id"),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                30.0,
                2,
                600,
                4,
                "W3C",
                false,
                null,
                "poc");
    }
}
