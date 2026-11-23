package com.argus.credentials;

import com.argus.common.ApiException;
import com.argus.credentials.model.CreateCredentialRequest;
import com.argus.credentials.model.CredentialView;
import com.argus.registry.AgentVersionRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * 凭据的生命周期管理。
 *
 * <p>边界：这里只做"存/查/停用"，不做 Langfuse 或 Agent 的实际出网调用；
 * 需要明文时通过 {@link #resolveSecret(String)} 在进程内取用，绝不经 HTTP 返回。
 */
@Service
public class CredentialService {

    public static final String STATUS_ACTIVE = "active";
    private static final Set<String> KINDS = Set.of("bearer_token", "api_key", "basic_auth");

    private final CredentialRepository repository;
    private final AgentVersionRepository versionRepository;
    private final CredentialCipher cipher;
    private final ObjectMapper mapper;
    private final SecureRandom random = new SecureRandom();

    public CredentialService(
            CredentialRepository repository,
            AgentVersionRepository versionRepository,
            CredentialCipher cipher,
            ObjectMapper mapper) {
        this.repository = repository;
        this.versionRepository = versionRepository;
        this.cipher = cipher;
        this.mapper = mapper;
    }

    public CredentialView create(CreateCredentialRequest request) {
        requireConfigured();
        String name = requireText(request.name(), "name", 200);
        String kind = requireText(request.kind(), "kind", 32);
        if (!KINDS.contains(kind)) {
            throw ApiException.badRequest("CREDENTIAL_KIND_UNSUPPORTED", "kind 只支持 " + KINDS);
        }
        Map<String, Object> secret = validateSecret(kind, request.secret());

        String id = "cred_" + HexFormat.of().formatHex(randomBytes(8));
        String plaintext;
        try {
            plaintext = mapper.writeValueAsString(secret);
        } catch (Exception e) {
            throw new IllegalStateException("凭据序列化失败", e);
        }
        CredentialCipher.Sealed sealed = cipher.seal(plaintext);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        repository.insert(new CredentialRepository.CredentialRow(
                id, name, kind, sealed.ciphertext(), sealed.nonce(), hintOf(kind, secret), STATUS_ACTIVE, now, now));

        return new CredentialView(id, name, kind, hintOf(kind, secret), STATUS_ACTIVE, now);
    }

    public List<CredentialView> list() {
        return repository.findAll().stream()
                .map(row -> new CredentialView(
                        row.id(), row.name(), row.kind(), row.hint(), row.status(), row.createdAt()))
                .toList();
    }

    public void delete(String id) {
        if (repository.findById(id).isEmpty()) {
            throw ApiException.notFound("CREDENTIAL_NOT_FOUND", "凭据不存在: " + id);
        }
        int references = versionRepository.countByCredentialId(id);
        if (references > 0) {
            throw ApiException.conflict(
                    "CREDENTIAL_IN_USE",
                    "该凭据被 " + references + " 个 AgentVersion 引用，先解绑再删除");
        }
        repository.deleteById(id);
    }

    /** 进程内取明文；仅限出站调用前拼装 Header 使用。 */
    public Map<String, Object> resolveSecret(String id) {
        requireConfigured();
        CredentialRepository.CredentialRow row = repository
                .findById(id)
                .orElseThrow(() -> ApiException.notFound("CREDENTIAL_NOT_FOUND", "凭据不存在: " + id));
        if (!STATUS_ACTIVE.equals(row.status())) {
            throw ApiException.badRequest("CREDENTIAL_DISABLED", "凭据已停用: " + id);
        }
        String plaintext = cipher.open(row.ciphertext(), row.nonce());
        try {
            return mapper.readValue(plaintext, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            throw new IllegalStateException("凭据内容不可解析", e);
        }
    }

    public boolean exists(String id) {
        return repository.existsById(id);
    }

    private Map<String, Object> validateSecret(String kind, Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            throw ApiException.badRequest("CREDENTIAL_SECRET_REQUIRED", "secret 不能为空");
        }
        Map<String, Object> secret = new LinkedHashMap<>();
        switch (kind) {
            case "bearer_token" -> secret.put("token", requireText(asString(raw.get("token")), "secret.token", 8192));
            case "api_key" -> secret.put("key", requireText(asString(raw.get("key")), "secret.key", 8192));
            case "basic_auth" -> {
                secret.put(
                        "username", requireText(asString(raw.get("username")), "secret.username", 256));
                secret.put(
                        "password", requireText(asString(raw.get("password")), "secret.password", 8192));
            }
            default -> throw ApiException.badRequest("CREDENTIAL_KIND_UNSUPPORTED", "不支持的 kind: " + kind);
        }
        return secret;
    }

    private String hintOf(String kind, Map<String, Object> secret) {
        if ("basic_auth".equals(kind)) {
            return String.valueOf(secret.get("username"));
        }
        String value = String.valueOf("api_key".equals(kind) ? secret.get("key") : secret.get("token"));
        return value.length() <= 4 ? "…" : "…" + value.substring(value.length() - 4);
    }

    private void requireConfigured() {
        if (!cipher.available()) {
            throw new ApiException(
                    503, "CREDENTIAL_KEY_MISSING", "服务端未配置 ARGUS_CREDENTIAL_KEY，无法保存或读取凭据");
        }
    }

    private byte[] randomBytes(int size) {
        byte[] bytes = new byte[size];
        random.nextBytes(bytes);
        return bytes;
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String requireText(String value, String field, int max) {
        if (value == null || value.isBlank()) {
            throw ApiException.badRequest("FIELD_REQUIRED", field + " 不能为空");
        }
        String trimmed = value.strip();
        if (trimmed.length() > max) {
            throw ApiException.badRequest("FIELD_TOO_LONG", field + " 超过 " + max + " 字符");
        }
        return trimmed;
    }
}
