package com.argus.registry;

import com.argus.common.ApiException;
import com.argus.registry.model.CreateAgentVersionRequest;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 请求体 → {@link AgentVersionSpec}。
 *
 * <p>校验规则逐条对应 Python 侧 {@code AgentVersionSpecValidator} + {@code security.validate_endpoint_url}，
 * 目的不是"更严格"，而是让同一份 body 在两侧得到同样的接受/拒绝结论与同样的摘要。
 */
public final class AgentSpecFactory {

    private static final Set<String> AUTH_SCHEMES = Set.of("none", "bearer", "api_key", "basic");
    private static final Set<String> FORBIDDEN_QUERY_KEYS =
            Set.of("token", "secret", "key", "password", "auth", "api_key", "apikey");
    private static final Pattern CREDENTIAL_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern HEADER_TOKEN = Pattern.compile("^[A-Za-z0-9!#$%&'*+.^_`|~-]+$");
    private static final Pattern ENVIRONMENT = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,63}$");
    private static final Set<String> SENSITIVE_HEADERS =
            Set.of("authorization", "proxy-authorization", "cookie", "set-cookie");

    private AgentSpecFactory() {
    }

    public static AgentVersionSpec from(CreateAgentVersionRequest request) {
        String endpoint = requireText(request.endpoint(), "endpoint");
        validateEndpoint(endpoint);

        String protocol = defaultIfBlank(request.protocol(), "HTTP_JSON");
        if (!"HTTP_JSON".equals(protocol)) {
            throw ApiException.badRequest("PROTOCOL_UNSUPPORTED", "只支持 HTTP_JSON，收到 " + protocol);
        }
        String method = defaultIfBlank(request.method(), "POST").toUpperCase(Locale.ROOT);
        if (!"POST".equals(method)) {
            throw ApiException.badRequest("METHOD_UNSUPPORTED", "只支持 POST，收到 " + method);
        }
        String trace = defaultIfBlank(request.tracePropagation(), "W3C");
        if (!"W3C".equals(trace)) {
            throw ApiException.badRequest("TRACE_PROPAGATION_UNSUPPORTED", "只支持 W3C，收到 " + trace);
        }

        double timeout = request.timeoutSeconds() == null ? 30.0 : request.timeoutSeconds();
        if (timeout < 1.0 || timeout > 600.0) {
            throw ApiException.badRequest("FIELD_OUT_OF_RANGE", "timeout_seconds 必须在 1–600 之间");
        }
        int retries = request.maxRetries() == null ? 2 : request.maxRetries();
        if (retries < 0 || retries > 10) {
            throw ApiException.badRequest("FIELD_OUT_OF_RANGE", "max_retries 必须在 0–10 之间");
        }
        int rateLimit = request.rateLimitPerMinute() == null ? 600 : request.rateLimitPerMinute();
        if (rateLimit < 1 || rateLimit > 10000) {
            throw ApiException.badRequest("FIELD_OUT_OF_RANGE", "rate_limit_per_minute 必须在 1–10000 之间");
        }
        int concurrency = request.maxConcurrency() == null ? 4 : request.maxConcurrency();
        if (concurrency < 1 || concurrency > 50) {
            throw ApiException.badRequest("FIELD_OUT_OF_RANGE", "max_concurrency 必须在 1–50 之间");
        }

        String credentialId = trimToNull(request.credentialId());
        String credentialRef = trimToNull(request.credentialRef());
        if (credentialId != null && credentialRef != null) {
            throw ApiException.badRequest("CREDENTIAL_CONFLICT", "credential_id 与 credential_ref 只能二选一");
        }
        if (credentialId != null && !CREDENTIAL_ID.matcher(credentialId).matches()) {
            throw ApiException.badRequest("CREDENTIAL_ID_INVALID", "credential_id 只能包含字母、数字、下划线与连字符");
        }

        Map<String, Object> httpAuth =
                request.httpAuth() == null ? null : normalizeAuth(request.httpAuth());
        // 未显式声明 http_auth 时保持 null（Python 侧 self.http_auth 同样为 None，摘要里不出现该键）；
        // 仅有凭据并不等于"声明了认证方式"，两者混同会让摘要凭空多一个键。
        String effectiveScheme = httpAuth == null
                ? (credentialId != null || credentialRef != null ? "bearer" : "none")
                : String.valueOf(httpAuth.get("scheme"));
        validateCredentialConsistency(effectiveScheme, credentialId != null || credentialRef != null, credentialRef);
        List<Map<String, Object>> httpHeaders = normalizeHeaders(request.httpHeaders(), effectiveScheme, httpAuth);

        String environment = trimToNull(request.environment());
        if (environment != null && !ENVIRONMENT.matcher(environment).matches()) {
            throw ApiException.badRequest("ENVIRONMENT_INVALID", "environment 只允许小写字母、数字与 . _ -");
        }
        // 与 Python 一致：绑定凭据却未声明环境时，冻结为 production，避免继承"跨环境可用"的旧行为。
        if (environment == null && credentialId != null) {
            environment = "production";
        }

        return new AgentVersionSpec(
                endpoint,
                protocol,
                method,
                request.requestMapping() == null ? Map.of() : Map.copyOf(request.requestMapping()),
                request.usageCostMapping(),
                request.requestSchema(),
                request.responseSchema(),
                credentialRef,
                credentialId,
                httpAuth,
                httpHeaders,
                request.responseMapping(),
                timeout,
                retries,
                rateLimit,
                concurrency,
                trace,
                Boolean.TRUE.equals(request.idempotent()),
                trimToNull(request.artifactRef()),
                environment);
    }

    /** 只做形状校验与默认值剔除；凭据是否配套由 {@link #validateCredentialConsistency} 负责。 */
    private static Map<String, Object> normalizeAuth(Map<String, Object> raw) {
        Object schemeValue = raw.get("scheme");
        if (schemeValue == null) {
            throw ApiException.badRequest("AUTH_SCHEME_REQUIRED", "http_auth.scheme 不能为空");
        }
        String scheme = String.valueOf(schemeValue);
        if (!AUTH_SCHEMES.contains(scheme)) {
            throw ApiException.badRequest("AUTH_SCHEME_UNSUPPORTED", "http_auth.scheme 只支持 none/bearer/api_key/basic");
        }
        String headerName = trimToNull((String) raw.get("header_name"));
        String prefix = raw.get("prefix") == null ? "" : String.valueOf(raw.get("prefix"));

        if ("api_key".equals(scheme)) {
            if (headerName == null) {
                throw ApiException.badRequest("AUTH_HEADER_REQUIRED", "api_key 认证必须提供 header_name");
            }
            validateHeaderName(headerName);
        } else if (headerName != null || !prefix.isEmpty()) {
            throw ApiException.badRequest("AUTH_HEADER_CONFLICT", "header_name/prefix 只对 api_key 生效");
        }

        // 与 Python 的 exclude_defaults 对齐：只保留实质字段，保证摘要稳定。
        Map<String, Object> normalized = new LinkedHashMap<>();
        normalized.put("scheme", scheme);
        if (headerName != null) {
            normalized.put("header_name", headerName);
        }
        if (!prefix.isEmpty()) {
            normalized.put("prefix", prefix);
        }
        return normalized;
    }

    private static void validateCredentialConsistency(String scheme, boolean credentialBound, String credentialRef) {
        if (!"none".equals(scheme) && !credentialBound) {
            throw ApiException.badRequest("CREDENTIAL_REQUIRED", "使用认证时必须提供 credential_id");
        }
        if ("none".equals(scheme) && credentialBound) {
            throw ApiException.badRequest("CREDENTIAL_CONFLICT", "scheme=none 时不能绑定凭据");
        }
        if (credentialRef != null && !"bearer".equals(scheme)) {
            throw ApiException.badRequest("CREDENTIAL_CONFLICT", "credential_ref 只支持 bearer");
        }
    }

    private static List<Map<String, Object>> normalizeHeaders(
            List<Map<String, Object>> rawHeaders, String scheme, Map<String, Object> httpAuth) {
        if (rawHeaders == null || rawHeaders.isEmpty()) {
            return List.of();
        }
        if (rawHeaders.size() > 32) {
            throw ApiException.badRequest("HEADER_LIMIT_EXCEEDED", "http_headers 最多 32 条");
        }
        List<Map<String, Object>> normalized = new ArrayList<>(rawHeaders.size());
        Set<String> seen = new LinkedHashSet<>();
        for (Map<String, Object> raw : rawHeaders) {
            String name = trimToNull((String) raw.get("name"));
            if (name == null) {
                throw ApiException.badRequest("HEADER_INVALID", "http_headers[].name 不能为空");
            }
            validateHeaderName(name);
            String value = trimToNull((String) raw.get("value"));
            String credentialId = trimToNull((String) raw.get("credential_id"));
            if ((value == null) == (credentialId == null)) {
                throw ApiException.badRequest("HEADER_INVALID", "每条 Header 必须且只能提供 value 或 credential_id");
            }
            if (value != null && (SENSITIVE_HEADERS.contains(name.toLowerCase(Locale.ROOT)))) {
                throw ApiException.badRequest("HEADER_INVALID", "敏感 Header 不允许明文 value，请改用 credential_id");
            }
            String prefix = raw.get("prefix") == null ? "" : String.valueOf(raw.get("prefix"));
            if (!prefix.isEmpty() && value != null) {
                throw ApiException.badRequest("HEADER_INVALID", "prefix 只能与 credential_id 一起使用");
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (!seen.add(lower)) {
                throw ApiException.badRequest("HEADER_CONFLICT", "http_headers 中存在重复名称: " + name);
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", name);
            if (value != null) {
                entry.put("value", value);
            }
            if (credentialId != null) {
                entry.put("credential_id", credentialId);
            }
            if (!prefix.isEmpty()) {
                entry.put("prefix", prefix);
            }
            normalized.add(entry);
        }

        String target = "api_key".equals(scheme)
                ? String.valueOf(httpAuth.get("header_name"))
                : "Authorization";
        if (!"none".equals(scheme) && seen.contains(target.toLowerCase(Locale.ROOT))) {
            throw ApiException.badRequest("HEADER_CONFLICT", "http_headers 与主认证头冲突: " + target);
        }
        return List.copyOf(normalized);
    }

    private static void validateHeaderName(String name) {
        if (!HEADER_TOKEN.matcher(name).matches()) {
            throw ApiException.badRequest("HEADER_INVALID", "非法 Header 名: " + name);
        }
    }

    private static void validateEndpoint(String endpoint) {
        URI uri;
        try {
            uri = new URI(endpoint);
        } catch (URISyntaxException e) {
            throw ApiException.badRequest("ENDPOINT_INVALID", "endpoint 不是合法 URL");
        }
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw ApiException.badRequest("ENDPOINT_INVALID", "endpoint 必须使用 http 或 https");
        }
        if (uri.getUserInfo() != null) {
            throw ApiException.badRequest("ENDPOINT_INVALID", "endpoint 不允许内嵌 user:pass@host");
        }
        String query = uri.getRawQuery();
        if (query != null) {
            for (String pair : query.split("&")) {
                if (pair.isEmpty()) {
                    continue;
                }
                String key = pair.split("=", 2)[0];
                String decoded = java.net.URLDecoder.decode(key, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                if (FORBIDDEN_QUERY_KEYS.contains(decoded)) {
                    throw ApiException.badRequest("ENDPOINT_INVALID", "endpoint 含敏感查询参数: " + key);
                }
            }
        }
    }

    private static String requireText(String value, String field) {
        String trimmed = trimToNull(value);
        if (trimmed == null) {
            throw ApiException.badRequest("FIELD_REQUIRED", field + " 不能为空");
        }
        return trimmed;
    }

    private static String defaultIfBlank(String value, String fallback) {
        String trimmed = trimToNull(value);
        return trimmed == null ? fallback : trimmed;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
