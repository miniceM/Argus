package com.argus.registry;

import com.argus.common.ApiException;
import com.argus.credentials.CredentialService;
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
    private final ObjectMapper mapper;

    public RegistryService(
            AgentRepository agentRepository,
            AgentVersionRepository versionRepository,
            CredentialService credentialService,
            ObjectMapper mapper) {
        this.agentRepository = agentRepository;
        this.versionRepository = versionRepository;
        this.credentialService = credentialService;
        this.mapper = mapper;
    }

    public AgentView createAgent(CreateAgentRequest request) {
        String name = requireText(request.name(), "name", 200);
        String id = request.id() == null || request.id().isBlank() ? slug(name) : request.id().strip();
        if (!AGENT_ID.matcher(id).matches()) {
            throw ApiException.badRequest(
                    "AGENT_ID_INVALID", "agent id 只允许小写字母、数字与 . _ -，长度 2–64");
        }
        if (agentRepository.existsById(id)) {
            throw ApiException.conflict("AGENT_EXISTS", "Agent 已存在: " + id);
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        agentRepository.insert(new AgentRepository.AgentRow(
                id, name, trimToNull(request.description()), STATUS_ACTIVE, now));
        return new AgentView(id, name, trimToNull(request.description()), STATUS_ACTIVE, 0, now);
    }

    public List<AgentView> listAgents() {
        return agentRepository.findAll().stream()
                .map(row -> new AgentView(
                        row.id(),
                        row.name(),
                        row.description(),
                        row.status(),
                        versionRepository.countByAgent(row.id()),
                        row.createdAt()))
                .toList();
    }

    public AgentView getAgent(String id) {
        AgentRepository.AgentRow row = agentRepository
                .findById(id)
                .orElseThrow(() -> ApiException.notFound("AGENT_NOT_FOUND", "Agent 不存在: " + id));
        return new AgentView(
                row.id(),
                row.name(),
                row.description(),
                row.status(),
                versionRepository.countByAgent(row.id()),
                row.createdAt());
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
