package com.argus.registry;

import com.argus.bridge.model.LangfuseCredentials;
import com.argus.common.ApiException;
import com.argus.credentials.CredentialCipher;
import com.argus.credentials.CredentialService;
import com.argus.credentials.LangfuseCredentialCodec;
import com.argus.registry.model.AgentVersionView;
import com.argus.registry.model.AgentView;
import com.argus.registry.model.CreateAgentRequest;
import com.argus.registry.model.CreateAgentVersionRequest;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Agent 与 AgentVersion 的注册。
 *
 * <p>两条不可让步的规则：
 * <ol>
 *   <li><b>版本不可变</b>：同 agent + 同版本号只能存在一份规格；摘要不同即 409，</li>
 *   <li><b>重复提交幂等</b>：摘要相同则返回既有记录，不新增行——重试不应该产生"第二个 v1"。</li>
 * </ol>
 */
@Service
public class RegistryService {

    private static final Pattern AGENT_ID = Pattern.compile("^[a-z0-9][a-z0-9._-]{1,63}$");
    private static final String STATUS_ACTIVE = "active";

    private final AgentRepository agentRepository;
    private final AgentVersionRepository versionRepository;
    private final CredentialService credentialService;
    private final LangfuseCredentialCodec credentialCodec;
    private final ObjectMapper mapper;

    public RegistryService(
            AgentRepository agentRepository,
            AgentVersionRepository versionRepository,
            CredentialService credentialService,
            LangfuseCredentialCodec credentialCodec,
            ObjectMapper mapper) {
        this.agentRepository = agentRepository;
        this.versionRepository = versionRepository;
        this.credentialService = credentialService;
        this.credentialCodec = credentialCodec;
        this.mapper = mapper;
    }

    /**
     * 注册 Agent，可同时绑定 Langfuse。
     *
     * <p>绑定放在 Agent 上而不是每轮评测：Langfuse 项目是"这个 Agent 的证据落在哪里"，
     * 属于 Agent 的固有属性，逐轮重复填写只会增加出错面。之后的评测直接复用这条绑定。
     */
    public AgentView createAgent(CreateAgentRequest request, LangfuseCredentials credentials) {
        String name = requireText(request.name(), "name", 200);
        String id = request.id() == null || request.id().isBlank() ? slug(name) : request.id().strip();
        if (!AGENT_ID.matcher(id).matches()) {
            throw ApiException.badRequest(
                    "AGENT_ID_INVALID", "agent id 只允许小写字母、数字与 . _ -，长度 2–64");
        }
        if (agentRepository.existsById(id)) {
            throw ApiException.conflict("AGENT_EXISTS", "Agent 已存在: " + id);
        }
        Sealed sealed = sealIfPresent(credentials);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        agentRepository.insert(new AgentRepository.AgentRow(
                id,
                name,
                trimToNull(request.description()),
                STATUS_ACTIVE,
                now,
                sealed.ciphertext(),
                sealed.nonce(),
                credentials == null ? null : credentials.baseUrl(),
                credentials == null ? null : credentials.projectId()));
        return agentView(agentRepository.findById(id).orElseThrow(), 0);
    }

    /**
     * 绑定/换绑 Langfuse。
     *
     * <p>只影响"之后新发起的评测"：已冻结的 Launch 各自保存着当时的凭据快照，
     * 换绑不会改写历史轮次的可追溯性。
     */
    public AgentView bindLangfuse(String agentId, LangfuseCredentials credentials) {
        AgentRepository.AgentRow agent = agentRepository
                .findById(agentId)
                .orElseThrow(() -> ApiException.notFound("AGENT_NOT_FOUND", "Agent 不存在: " + agentId));
        if (credentials == null) {
            throw ApiException.badRequest(
                    "LANGFUSE_CREDENTIAL_REQUIRED",
                    "绑定 Langfuse 需要同时提供 base_url / public_key / secret_key");
        }
        Sealed sealed = sealIfPresent(credentials);
        agentRepository.updateLangfuse(
                agentId,
                sealed.ciphertext(),
                sealed.nonce(),
                credentials.baseUrl(),
                credentials.projectId());
        return agentView(
                agentRepository.findById(agentId).orElseThrow(),
                versionRepository.countByAgent(agentId));
    }

    /** 解绑：之后该 Agent 无法发起新评测，历史 Launch 不受影响。 */
    public AgentView unbindLangfuse(String agentId) {
        if (!agentRepository.existsById(agentId)) {
            throw ApiException.notFound("AGENT_NOT_FOUND", "Agent 不存在: " + agentId);
        }
        agentRepository.updateLangfuse(agentId, null, null, null, null);
        return agentView(
                agentRepository.findById(agentId).orElseThrow(),
                versionRepository.countByAgent(agentId));
    }

    public List<AgentView> listAgents() {
        return agentRepository.findAll().stream()
                .map(row -> agentView(row, versionRepository.countByAgent(row.id())))
                .toList();
    }

    public AgentView getAgent(String id) {
        AgentRepository.AgentRow row = agentRepository
                .findById(id)
                .orElseThrow(() -> ApiException.notFound("AGENT_NOT_FOUND", "Agent 不存在: " + id));
        return agentView(row, versionRepository.countByAgent(row.id()));
    }

    private static AgentView agentView(AgentRepository.AgentRow row, int versionCount) {
        return new AgentView(
                row.id(),
                row.name(),
                row.description(),
                row.status(),
                versionCount,
                row.createdAt(),
                row.langfuseBound(),
                row.langfuseBaseUrl(),
                row.langfuseProjectId());
    }

    /** 密文容器；未提供凭据时两项都是 null（表示"这次不绑定"）。 */
    private record Sealed(String ciphertext, String nonce) {
    }

    /**
     * 加密凭据。未配置 `ARGUS_CREDENTIAL_KEY` 时明确拒绝，
     * 不允许退化成明文落库——那比"绑不上"危险得多。
     */
    private Sealed sealIfPresent(LangfuseCredentials credentials) {
        if (credentials == null) {
            return new Sealed(null, null);
        }
        if (!credentialCodec.available()) {
            throw ApiException.conflict(
                    "CREDENTIAL_KEY_UNAVAILABLE",
                    "未配置 ARGUS_CREDENTIAL_KEY，无法加密保存 Langfuse 凭据");
        }
        CredentialCipher.Sealed sealed = credentialCodec.seal(credentials);
        return new Sealed(sealed.ciphertext(), sealed.nonce());
    }

    public AgentVersionView createVersion(String agentId, CreateAgentVersionRequest request) {
        AgentRepository.AgentRow agent = agentRepository
                .findById(agentId)
                .orElseThrow(() -> ApiException.notFound("AGENT_NOT_FOUND", "Agent 不存在: " + agentId));
        if (!STATUS_ACTIVE.equals(agent.status())) {
            throw ApiException.conflict("AGENT_DISABLED", "Agent 当前不可注册新版本: " + agent.status());
        }
        String version = requireText(request.version(), "version", 64);
        if (version.chars().anyMatch(Character::isWhitespace)) {
            throw ApiException.badRequest("VERSION_INVALID", "version 不能包含空白字符");
        }

        AgentVersionSpec spec = AgentSpecFactory.from(request);
        if (spec.credentialId() != null && !credentialService.exists(spec.credentialId())) {
            throw ApiException.badRequest("CREDENTIAL_NOT_FOUND", "credential_id 不存在: " + spec.credentialId());
        }
        String digest = spec.specDigest();

        var existing = versionRepository.findByAgentAndVersion(agentId, version);
        if (existing.isPresent()) {
            return replayOrReject(existing.get(), digest);
        }

        String id = UUID.randomUUID().toString();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        try {
            versionRepository.insert(new AgentVersionRepository.VersionRow(
                    id,
                    agentId,
                    version,
                    writeSpec(spec),
                    digest,
                    spec.endpoint(),
                    spec.environment(),
                    spec.credentialId(),
                    now));
        } catch (DuplicateKeyException race) {
            // 并发注册同一版本：以先写入者为准，再走一次幂等判定。
            var winner = versionRepository
                    .findByAgentAndVersion(agentId, version)
                    .orElseThrow(() -> ApiException.conflict("AGENT_VERSION_CONFLICT", "并发写入冲突，请重试"));
            return replayOrReject(winner, digest);
        }
        return new AgentVersionView(
                id,
                agentId,
                version,
                digest,
                spec.endpoint(),
                spec.environment(),
                spec.credentialId(),
                now,
                spec.toStoragePayload());
    }

    public List<AgentVersionView> listVersions(String agentId) {
        if (!agentRepository.existsById(agentId)) {
            throw ApiException.notFound("AGENT_NOT_FOUND", "Agent 不存在: " + agentId);
        }
        return versionRepository.findByAgent(agentId).stream()
                .map(row -> toView(row, false))
                .toList();
    }

    public AgentVersionView getVersion(String versionId) {
        AgentVersionRepository.VersionRow row = versionRepository
                .findById(versionId)
                .orElseThrow(() -> ApiException.notFound("AGENT_VERSION_NOT_FOUND", "版本不存在: " + versionId));
        return toView(row, true);
    }

    private AgentVersionView replayOrReject(AgentVersionRepository.VersionRow existing, String digest) {
        if (existing.specDigest().equals(digest)) {
            return toView(existing, false);
        }
        throw ApiException.conflict(
                "AGENT_VERSION_CONFLICT",
                "版本 " + existing.agentId() + ":" + existing.version() + " 已存在且规格不同（"
                        + existing.specDigest() + " != " + digest + "），版本不可覆盖，请换版本号");
    }

    private AgentVersionView toView(AgentVersionRepository.VersionRow row, boolean withSpec) {
        AgentVersionView view = new AgentVersionView(
                row.id(),
                row.agentId(),
                row.version(),
                row.specDigest(),
                row.endpoint(),
                row.environment(),
                row.credentialId(),
                row.createdAt(),
                null);
        return withSpec ? new AgentVersionView(
                view.id(),
                view.agentId(),
                view.version(),
                view.specDigest(),
                view.endpoint(),
                view.environment(),
                view.credentialId(),
                view.createdAt(),
                readSpec(row.specJson())) : view;
    }

    private String writeSpec(AgentVersionSpec spec) {
        try {
            return mapper.writeValueAsString(spec.toStoragePayload());
        } catch (Exception e) {
            throw new IllegalStateException("规格序列化失败", e);
        }
    }

    private Map<String, Object> readSpec(String json) {
        try {
            return mapper.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {
            });
        } catch (Exception e) {
            throw new IllegalStateException("规格反序列化失败", e);
        }
    }

    private static String slug(String name) {
        String slug = name.strip().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
        slug = slug.replaceAll("^-+|-+$", "");
        if (slug.length() < 2) {
            throw ApiException.badRequest("AGENT_ID_INVALID", "无法从名称推导 agent id，请显式提供 id");
        }
        return slug.length() > 64 ? slug.substring(0, 64) : slug;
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

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
