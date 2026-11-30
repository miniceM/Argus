package com.argus.launch;

import com.argus.bridge.LangfuseBridgeClient;
import com.argus.bridge.model.DatasetSnapshot;
import com.argus.bridge.model.LangfuseCredentials;
import com.argus.canonical.PythonJson;
import com.argus.common.ApiException;
import com.argus.credentials.CredentialCipher;
import com.argus.credentials.LangfuseCredentialCodec;
import com.argus.evaluation.EvaluatorBinding;
import com.argus.evaluation.EvaluatorCatalog;
import com.argus.evaluation.EvaluatorDefinition;
import com.argus.evaluation.QualityPolicy;
import com.argus.evaluation.QualityRule;
import com.argus.launch.model.CreateLaunchRequest;
import com.argus.launch.model.LaunchView;
import com.argus.registry.AgentRepository;
import com.argus.registry.AgentVersionRepository;
import com.argus.runtime.RunnerIdentity;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Launch 冻结。
 *
 * <p>这个类的唯一职责：把"这次要测什么、按什么判、怎么比"固定下来，写成一个不可变 Manifest。
 * 它不执行、不评分、不判 PASS/FAIL —— 那些属于后续阶段。
 *
 * <p>冻结的输入全部来自有身份的来源：
 * <ul>
 *   <li>数据集 → A 模块从 Langfuse 读取，返回带 `snapshot_digest` 的快照；</li>
 *   <li>Agent 版本 → B 的 Registry，带 `spec_digest`；</li>
 *   <li>评测指标 → 冻结目录（Python 导出的测量语义）；</li>
 *   <li>Runner → 进程身份，`dev`/`latest` 直接拒绝。</li>
 * </ul>
 */
@Service
public class LaunchService {

    private static final String STATUS_FROZEN = "FROZEN";
    private static final String CONCLUSION_UNKNOWN = "unknown";

    private final AgentRepository agentRepository;
    private final AgentVersionRepository versionRepository;
    private final EvaluatorCatalog catalog;
    private final RunnerIdentity runner;
    private final LangfuseBridgeClient bridge;
    private final LaunchRepository repository;
    private final DatasetSnapshotRepository snapshots;
    private final LangfuseCredentialCodec credentialCodec;
    private final ObjectMapper mapper;

    public LaunchService(
            AgentRepository agentRepository,
            AgentVersionRepository versionRepository,
            EvaluatorCatalog catalog,
            RunnerIdentity runner,
            LangfuseBridgeClient bridge,
            LaunchRepository repository,
            DatasetSnapshotRepository snapshots,
            LangfuseCredentialCodec credentialCodec,
            ObjectMapper mapper) {
        this.agentRepository = agentRepository;
        this.versionRepository = versionRepository;
        this.catalog = catalog;
        this.runner = runner;
        this.bridge = bridge;
        this.repository = repository;
        this.snapshots = snapshots;
        this.credentialCodec = credentialCodec;
        this.mapper = mapper;
    }

    /**
     * 冻结一轮评测。
     *
     * <p>Langfuse 连接来自 **Agent 级绑定**（注册 Agent 时绑定，或 `PUT /agents/{id}/langfuse` 换绑），
     * 每轮评测不必重复传凭据。`fallbackCredentials` 只为兼容脚本/调试场景保留：
     * Agent 未绑定时才使用，且不会回写到 Agent。
     *
     * <p>无论来源是哪一种，凭据都会加密冻结进本轮 Launch——Agent 之后换绑不影响历史可追溯性，
     * 后台同步与托管评分采纳也只读本轮的快照。
     */
    public LaunchView create(CreateLaunchRequest request, LangfuseCredentials fallbackCredentials) {
        String agentId = requireText(request.agentId(), "agent_id");
        String agentVersion = requireText(request.agentVersion(), "agent_version");
        String datasetName = requireText(request.datasetName(), "dataset_name");

        if (request.idempotencyKey() != null && !request.idempotencyKey().isBlank()) {
            var existing = repository.findByIdempotencyKey(request.idempotencyKey().strip());
            if (existing.isPresent()) {
                return toView(existing.get(), true);
            }
        }

        // 身份检查放在最前：身份不可用是环境问题，不该等到查完 Agent 才暴露，
        // 也不该因为"Agent 恰好不存在"而给出误导性的 404。
        Map<String, Object> runnerPayload = runner.requireReliable();

        AgentRepository.AgentRow agent = agentRepository
                .findById(agentId)
                .orElseThrow(() -> ApiException.notFound("AGENT_NOT_FOUND", "Agent 不存在: " + agentId));
        if (!"active".equals(agent.status())) {
            throw ApiException.conflict("AGENT_DISABLED", "Agent 当前不可发起评测: " + agent.status());
        }

        // Agent 绑定优先：这才是常规路径。header 兜底只为兼容老脚本，不回写 Agent。
        LangfuseCredentials credentials = credentialCodec.open(
                agent.langfuseCiphertext(), agent.langfuseNonce());
        String connectionSource = "BOUND";
        if (credentials == null) {
            credentials = fallbackCredentials;
            connectionSource = "REQUEST_SCOPED";
        }
        if (credentials == null) {
            throw ApiException.badRequest(
                    "AGENT_LANGFUSE_NOT_BOUND",
                    "Agent " + agentId + " 还没绑定 Langfuse，请先绑定（PUT /api/v1/agents/"
                            + agentId + "/langfuse），之后再发起评测");
        }
        if (!credentialCodec.available()) {
            throw ApiException.conflict(
                    "CREDENTIAL_KEY_UNAVAILABLE",
                    "未配置 ARGUS_CREDENTIAL_KEY，无法加密保存 Langfuse 凭据");
        }
        // 冻结一份凭据快照到本轮：Agent 换绑后，这一轮的证据仍能自证落在哪个项目。
        CredentialCipher.Sealed sealed = credentialCodec.seal(credentials);

        AgentVersionRepository.VersionRow version = versionRepository
                .findByAgentAndVersion(agentId, agentVersion)
                .orElseThrow(() -> ApiException.notFound(
                        "AGENT_VERSION_NOT_FOUND", "版本不存在: " + agentId + ":" + agentVersion));

        Map<String, Object> spec = readSpec(version.specJson());
        String environment = resolveEnvironment(request.environment(), spec);

        DatasetSnapshot snapshot = bridge.dataset(datasetName, blankToNull(request.datasetVersion()), credentials);

        // 冻结的同时把快照内容单独登记一份：Launch 只存 digest，而"digest 到底对应哪些题目"
        // 必须能自证。Langfuse 上的数据集之后被编辑，也不影响已发生评测的可追溯性。
        snapshots.recordIfAbsent(new DatasetSnapshotRepository.SnapshotRow(
                snapshot.snapshotDigest(),
                snapshot.datasetName(),
                snapshot.datasetId(),
                snapshot.datasetVersion(),
                snapshot.itemsCount(),
                writeJson(ManifestBuilder.datasetBlock(snapshot)),
                OffsetDateTime.now(ZoneOffset.UTC)));

        List<EvaluatorDefinition> selected = selectEvaluators(request.evaluatorIds());
        List<EvaluatorBinding> bindings = new ArrayList<>(
                selected.stream().map(definition -> EvaluatorBinding.freeze(definition, runnerPayload)).toList());
        // 托管评分是"只采纳、不执行"，与内置指标并列进入冻结指标集合，才能参与判定与门禁。
        bindings.addAll(managedBindings(request.managedScores(), runnerPayload, bindings));

        QualityPolicy policy = buildPolicy(request.qualityPolicy(), bindings);
        int maxConcurrency = resolveConcurrency(request.maxConcurrency(), spec);

        Map<String, Object> manifest = ManifestBuilder.build(
                snapshot,
                agentBlock(agentId, version, spec, environment),
                bindings,
                policy,
                runnerPayload,
                langfuseConnection(credentials, connectionSource),
                environment,
                executionPolicy(spec, maxConcurrency));

        String manifestJson = writeJson(manifest);
        String manifestDigest = PythonJson.digestRaw(manifest);
        Map<String, Object> contractDigests = asMap(manifest.get("contract_digests"));

        String id = UUID.randomUUID().toString();
        String name = blankToNull(request.name()) == null
                ? agentId + "-" + agentVersion + "-" + datasetName
                : request.name().strip();

        LaunchRepository.LaunchRow row = new LaunchRepository.LaunchRow(
                id,
                name,
                STATUS_FROZEN,
                CONCLUSION_UNKNOWN,
                agentId,
                agentVersion,
                version.id(),
                datasetName,
                snapshot.datasetVersion(),
                snapshot.datasetId(),
                snapshot.snapshotDigest(),
                environment,
                manifestJson,
                manifestDigest,
                String.valueOf(asMap(contractDigests.get("measurement")).get("digest")),
                String.valueOf(asMap(contractDigests.get("quality_policy")).get("digest")),
                String.valueOf(asMap(contractDigests.get("aggregation_comparison")).get("digest")),
                blankToNull(request.idempotencyKey()),
                sealed.ciphertext(),
                sealed.nonce(),
                credentials.baseUrl(),
                credentials.projectId(),
                OffsetDateTime.now(ZoneOffset.UTC));

        try {
            repository.insert(row);
        } catch (DuplicateKeyException race) {
            // 并发同 idempotency_key：以先写入者为准，保证"重试不会产生第二个 Launch"。
            return repository
                    .findByIdempotencyKey(row.idempotencyKey())
                    .map(existing -> toView(existing, true))
                    .orElseThrow(() -> ApiException.conflict("LAUNCH_CONFLICT", "并发创建冲突，请重试"));
        }
        return toView(row, true);
    }

    public List<LaunchView> list() {
        return repository.findAll().stream().map(row -> toView(row, false)).toList();
    }

    public LaunchView get(String id) {
        return repository
                .findById(id)
                .map(row -> toView(row, true))
                .orElseThrow(() -> ApiException.notFound("LAUNCH_NOT_FOUND", "Launch 不存在: " + id));
    }

    // ---- 组装 ----

    private List<EvaluatorDefinition> selectEvaluators(List<String> evaluatorIds) {
        if (evaluatorIds == null || evaluatorIds.isEmpty()) {
            return catalog.defaultSelected();
        }
        List<EvaluatorDefinition> selected = new ArrayList<>();
        for (String raw : evaluatorIds) {
            String id = requireText(raw, "evaluator_ids[]");
            String[] parts = id.split("@", 2);
            selected.add(catalog
                    .find(parts[0], parts.length > 1 ? parts[1] : null)
                    .orElseThrow(() -> ApiException.badRequest(
                            "EVALUATOR_UNKNOWN", "未知的评测指标: " + id + "（可用值见 /api/v1/evaluators）")));
        }
        return selected;
    }

    /**
     * 把请求里的托管评分转成冻结绑定。
     *
     * <p>三条校验：id 不能与内置指标重名（否则评分表唯一约束会冲突）、`score_name` 必填
     * （否则无从在 Langfuse 上定位分数）、`rule_id` 可选但强烈建议——它是防串的唯一依据。
     */
    private List<EvaluatorBinding> managedBindings(
            List<CreateLaunchRequest.ManagedScoreRequest> requested,
            Map<String, Object> runner,
            List<EvaluatorBinding> existing) {
        if (requested == null || requested.isEmpty()) {
            return List.of();
        }
        java.util.Set<String> used = new java.util.HashSet<>();
        existing.forEach(binding -> used.add(binding.evaluatorId()));

        List<EvaluatorBinding> result = new ArrayList<>();
        for (CreateLaunchRequest.ManagedScoreRequest raw : requested) {
            String evaluatorId = requireText(raw.evaluatorId(), "managed_scores[].evaluator_id");
            if (!used.add(evaluatorId)) {
                throw ApiException.badRequest("EVALUATOR_DUPLICATE", "评测指标 id 重复: " + evaluatorId);
            }
            String scoreName = blankToNull(raw.scoreName());
            if (scoreName == null) {
                throw ApiException.badRequest(
                        "MANAGED_SCORE_NAME_REQUIRED", "managed_scores[].score_name 不能为空");
            }
            String resultType = blankToNull(raw.resultType()) == null
                    ? "numeric"
                    : raw.resultType().strip().toLowerCase(java.util.Locale.ROOT);
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("score_name", scoreName);
            if (blankToNull(raw.ruleId()) != null) {
                params.put("rule_id", raw.ruleId().strip());
            }
            params.put("operator", blankToNull(raw.operator()) == null ? ">=" : raw.operator().strip());

            result.add(EvaluatorBinding.managed(
                    evaluatorId,
                    resultType,
                    raw.threshold() == null ? 0.5 : raw.threshold(),
                    blankToNull(raw.direction()) == null ? "higher_is_better" : raw.direction().strip(),
                    raw.critical() != null && raw.critical(),
                    params,
                    runner));
        }
        return result;
    }

    private QualityPolicy buildPolicy(
            CreateLaunchRequest.QualityPolicyRequest requested, List<EvaluatorBinding> bindings) {
        if (requested == null || requested.rules() == null || requested.rules().isEmpty()) {
            return QualityPolicy.defaultPolicy(bindings);
        }
        Map<String, EvaluatorBinding> byId = new LinkedHashMap<>();
        bindings.forEach(binding -> byId.put(binding.evaluatorId(), binding));

        List<QualityRule> rules = new ArrayList<>();
        for (CreateLaunchRequest.QualityRuleRequest rule : requested.rules()) {
            String evaluatorId = requireText(rule.evaluatorId(), "quality_policy.rules[].evaluator_id");
            EvaluatorBinding binding = byId.get(evaluatorId);
            if (binding == null) {
                throw ApiException.badRequest(
                        "QUALITY_POLICY_EVALUATOR_UNKNOWN",
                        "规则引用了本次未选择的评测指标 '" + evaluatorId + "'");
            }
            rules.add(new QualityRule(
                    evaluatorId,
                    blankToNull(rule.operator()),
                    rule.threshold(),
                    rule.expectedValue(),
                    blankToNull(rule.resultType()) == null ? binding.resultType() : rule.resultType(),
                    rule.required() == null || rule.required(),
                    rule.critical() != null && rule.critical(),
                    QualityPolicy.UNKNOWN_HANDLING_BLOCKS_RELEASE,
                    blankToNull(rule.note())));
        }
        return QualityPolicy.freeze(
                blankToNull(requested.policyId()) == null ? "launch-policy" : requested.policyId(),
                blankToNull(requested.version()) == null ? QualityPolicy.SCHEMA_VERSION : requested.version(),
                rules,
                bindings,
                blankToNull(requested.description()));
    }

    private Map<String, Object> agentBlock(
            String agentId, AgentVersionRepository.VersionRow version, Map<String, Object> spec, String environment) {
        Map<String, Object> agent = new LinkedHashMap<>();
        agent.put("agent_id", agentId);
        agent.put("version", version.version());
        agent.put("agent_version_id", version.id());
        agent.put("endpoint", version.endpoint());
        agent.put("protocol", spec.get("protocol"));
        agent.put("method", spec.get("method"));
        agent.put("request_mapping", spec.getOrDefault("request_mapping", Map.of()));
        agent.put("usage_cost_mapping", spec.get("usage_cost_mapping"));
        agent.put("credential_ref", spec.get("credential_ref"));
        agent.put("credential_id", spec.get("credential_id"));
        putIfPresent(agent, "http_auth", spec.get("http_auth"));
        putIfPresent(agent, "http_headers", spec.get("http_headers"));
        putIfPresent(agent, "response_mapping", spec.get("response_mapping"));
        agent.put("spec_digest", version.specDigest());
        agent.put("artifact_ref", spec.get("artifact_ref"));
        agent.put("is_idempotent", spec.getOrDefault("is_idempotent", false));
        agent.put("environment", environment);
        return agent;
    }

    private Map<String, Object> executionPolicy(Map<String, Object> spec, int maxConcurrency) {
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("max_concurrency", maxConcurrency);
        policy.put("timeout_seconds", spec.get("timeout_seconds"));
        policy.put("max_retries", spec.get("max_retries"));
        policy.put("rate_limit_per_minute", spec.get("rate_limit_per_minute"));
        return policy;
    }

    /**
     * 记录本轮访问 Langfuse 的"路由来源"，但**不落任何密钥**。
     *
     * <p>`BOUND` 与 Python 的取值一致：来自 Agent 级绑定；`REQUEST_SCOPED` 是 Java 侧
     * 额外保留的兜底来源（Agent 未绑定、请求头临时给了凭据）。两种来源都在冻结时
     * 固化了 base_url / project_id，之后 Agent 换绑也不会改变这一轮的记录。
     */
    private Map<String, Object> langfuseConnection(LangfuseCredentials credentials, String source) {
        Map<String, Object> connection = new LinkedHashMap<>();
        connection.put("source", source);
        connection.put("base_url", credentials.baseUrl());
        connection.put("project_id", credentials.projectId());
        connection.put("credential_id", null);
        connection.put("credential_version", null);
        return connection;
    }

    private String resolveEnvironment(String requested, Map<String, Object> spec) {
        String versionEnv = blankToNull((String) spec.get("environment"));
        String env = blankToNull(requested) == null ? versionEnv : requested.strip();
        if (env == null) {
            throw ApiException.badRequest(
                    "ENVIRONMENT_REQUIRED", "必须声明 environment（或给 AgentVersion 固定环境）");
        }
        if (versionEnv != null && !versionEnv.equals(env)) {
            throw ApiException.badRequest(
                    "ENVIRONMENT_MISMATCH",
                    "Launch 环境 '" + env + "' 与 AgentVersion 冻结环境 '" + versionEnv + "' 不一致");
        }
        return env;
    }

    private int resolveConcurrency(Integer requested, Map<String, Object> spec) {
        int limit = spec.get("max_concurrency") instanceof Number number ? number.intValue() : 4;
        if (requested == null) {
            return limit;
        }
        if (requested > limit) {
            throw ApiException.badRequest(
                    "CONCURRENCY_EXCEEDS_VERSION_LIMIT",
                    "请求并发 " + requested + " 超过 AgentVersion 上限 " + limit);
        }
        return requested;
    }

    private LaunchView toView(LaunchRepository.LaunchRow row, boolean withManifest) {
        LaunchView view = new LaunchView(
                row.id(),
                row.name(),
                row.status(),
                row.qualityConclusion(),
                row.agentId(),
                row.agentVersion(),
                row.datasetName(),
                row.datasetVersion(),
                row.datasetId(),
                row.snapshotDigest(),
                row.environment(),
                row.manifestDigest(),
                row.measurementDigest(),
                row.qualityPolicyDigest(),
                row.aggregationDigest(),
                row.createdAt(),
                null);
        if (!withManifest) {
            return view;
        }
        return new LaunchView(
                view.id(),
                view.name(),
                view.status(),
                view.qualityConclusion(),
                view.agentId(),
                view.agentVersion(),
                view.datasetName(),
                view.datasetVersion(),
                view.datasetId(),
                view.snapshotDigest(),
                view.environment(),
                view.manifestDigest(),
                view.measurementDigest(),
                view.qualityPolicyDigest(),
                view.aggregationDigest(),
                view.createdAt(),
                readManifest(row.manifestJson()));
    }

    private Map<String, Object> readSpec(String json) {
        try {
            return mapper.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {
            });
        } catch (Exception e) {
            throw new IllegalStateException("版本规格不可解析", e);
        }
    }

    private Map<String, Object> readManifest(String json) {
        try {
            return mapper.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {
            });
        } catch (Exception e) {
            throw new IllegalStateException("Manifest 不可解析", e);
        }
    }

    private String writeJson(Map<String, Object> manifest) {
        try {
            return mapper.writeValueAsString(manifest);
        } catch (Exception e) {
            throw new IllegalStateException("Manifest 序列化失败", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : Map.of();
    }

    private static void putIfPresent(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw ApiException.badRequest("FIELD_REQUIRED", field + " 不能为空");
        }
        return value.strip();
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
