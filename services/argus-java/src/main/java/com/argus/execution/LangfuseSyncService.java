package com.argus.execution;

import com.argus.bridge.LangfuseBridgeClient;
import com.argus.bridge.LangfuseLinkService;
import com.argus.bridge.model.DatasetRunSync;
import com.argus.bridge.model.LangfuseCredentials;
import com.argus.common.ApiException;
import com.argus.credentials.LangfuseCredentialCodec;
import com.argus.launch.LaunchRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 把一次评测同步成 Langfuse Dataset Run，让"跳 Langfuse 看对比详情"真正可用。
 *
 * <p>职责边界：Java 只准备"这次跑了什么"（条目、trace_id、输出、评分、结论），
 * 由 Bridge 负责写 trace 与 run item 并反查 `run_id`（Langfuse 交互只能在 A 模块）。
 *
 * <p>幂等：已有 `run_id` 时不重复同步（`force=true` 可强制重试）；
 * Bridge 侧对重复条目记 `items_skipped`，所以重试不会产生重复证据。
 *
 * <p>失败不阻塞评测：调用方（worker finalize）只记录日志，评测结论仍以本地证据为准。
 */
@Service
public class LangfuseSyncService {

    private static final Logger log = LoggerFactory.getLogger(LangfuseSyncService.class);
    private static final int RUN_NAME_ID_LENGTH = 12;

    private final LaunchRepository launches;
    private final LaunchExecutionService execution;
    private final LangfuseBridgeClient bridge;
    private final LangfuseLinkService links;
    private final BaselineService baselines;
    private final LangfuseCredentialCodec credentialCodec;
    private final ObjectMapper mapper;
    private final boolean enabled;

    public LangfuseSyncService(
            LaunchRepository launches,
            LaunchExecutionService execution,
            LangfuseBridgeClient bridge,
            LangfuseLinkService links,
            BaselineService baselines,
            LangfuseCredentialCodec credentialCodec,
            ObjectMapper mapper,
            @Value("${argus.langfuse.sync-enabled:true}") boolean enabled) {
        this.launches = launches;
        this.execution = execution;
        this.bridge = bridge;
        this.links = links;
        this.baselines = baselines;
        this.credentialCodec = credentialCodec;
        this.mapper = mapper;
        this.enabled = enabled;
    }

    /** run 名与 Python 一致：`argus-<launchId 前 12 位>`，便于两代结果在 Langfuse 里对照。 */
    static String runName(String launchId) {
        String prefix = launchId.length() <= RUN_NAME_ID_LENGTH ? launchId : launchId.substring(0, RUN_NAME_ID_LENGTH);
        return "argus-" + prefix;
    }

    /**
     * 同步一次。`force=false` 时已有 run 直接返回；`force=true` 重新提交（条目重复由 Bridge 跳过）。
     */
    public Map<String, Object> sync(String launchId, boolean force) {
        LaunchRepository.LaunchRow launch = launches.findById(launchId).orElseThrow(
                () -> ApiException.notFound("LAUNCH_NOT_FOUND", "Launch 不存在: " + launchId));
        if (!enabled && !force) {
            throw ApiException.conflict("LANGFUSE_SYNC_DISABLED", "Langfuse 同步已关闭（ARGUS_LANGFUSE_SYNC_ENABLED=false）");
        }
        // 本轮绑定的 Langfuse 凭据（A 不再读环境变量，必须由 B 解密后透传）。
        LangfuseCredentials credentials = credentialCodec.open(
                launch.langfuseCiphertext(), launch.langfuseNonce());
        if (credentials == null) {
            // 没有绑定就"无需同步"：不报错、不写任何远端，保持本地结论可用。
            Map<String, Object> skipped = new LinkedHashMap<>();
            skipped.put("launch_id", launchId);
            skipped.put("sync_mode", "NOT_BOUND");
            skipped.put("skipped", true);
            skipped.put("reason", "该轮没有绑定 Langfuse，无需同步");
            return skipped;
        }
        if (!force) {
            var existing = launches.langfuseRun(launchId);
            // 有"身份"才算已同步：v3 是 run_id，v4 是 experiment_id。
            // TRACES_ONLY 不算，允许再试（服务端升级后可能恢复）。
            boolean synced = existing.isPresent()
                    && ((existing.get().runId() != null && !existing.get().runId().isBlank())
                            || (existing.get().experimentId() != null
                                    && !existing.get().experimentId().isBlank()));
            if (synced) {
                Map<String, Object> body = view(launch, existing.get().runId(), existing.get().runPath(),
                        existing.get().syncMode(), existing.get().experimentId(), null);
                body.put("reused", true);
                return body;
            }
        }

        Map<String, Object> status = execution.status(launchId);
        List<Map<String, Object>> items = buildItems(launch, status);
        if (items.isEmpty()) {
            throw ApiException.conflict(
                    "LANGFUSE_SYNC_NO_ITEMS", "该 Launch 没有可同步的执行条目（没有 trace_id）");
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("dataset_name", launch.datasetName());
        payload.put("run_name", runName(launchId));
        payload.put("description", "Argus 评测 · " + launch.name());
        payload.put("environment", launch.environment());
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("launch_id", launchId);
        metadata.put("agent_id", launch.agentId());
        metadata.put("agent_version", launch.agentVersion());
        metadata.put("snapshot_digest", launch.snapshotDigest());
        metadata.put("quality_conclusion", status.get("quality_conclusion"));
        payload.put("metadata", metadata);
        payload.put("items", items);

        DatasetRunSync result;
        try {
            result = bridge.syncDatasetRun(payload, credentials);
        } catch (RuntimeException e) {
            log.warn("Langfuse 同步失败 launch={}: {}", launchId, e.getMessage());
            throw new ApiException(502, "LANGFUSE_SYNC_FAILED", "同步到 Langfuse 失败: " + e.getMessage());
        }

        String mode = result.syncMode() == null || result.syncMode().isBlank()
                ? "TRACES_ONLY"
                : result.syncMode();
        boolean hasPath = result.runUrlPath() != null && !result.runUrlPath().isBlank();
        launches.updateLangfuseRun(
                launchId,
                blankToNull(result.runId()),
                hasPath ? result.runUrlPath() : null,
                mode,
                blankToNull(result.experimentId()));

        Map<String, Object> body = view(
                launch, result.runId(), result.runUrlPath(), mode, result.experimentId(),
                result.unsupportedReason());
        body.put("experiment_sync", mode);
        body.put("reused", false);
        body.put("items_linked", result.itemsLinked());
        body.put("items_skipped", result.itemsSkipped());
        body.put("items_failed", result.itemsFailed());
        body.put("traces", result.traces());
        body.put("scores_written", result.scoresWritten());
        body.put("scores_skipped", result.scoresSkipped());
        // OTLP 摄入是异步的：false 表示"链接有效但 Langfuse 还在处理"，不是失败
        body.put("experiment_visible", result.experimentVisible());
        return body;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** 组装条目：没有 trace_id 的条目无法挂到运行上，直接略过（不伪造）。 */
    private List<Map<String, Object>> buildItems(LaunchRepository.LaunchRow launch, Map<String, Object> status) {
        Map<String, Map<String, Object>> samples = datasetSamples(launch.manifestJson());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Object raw : asListOfMaps(status.get("items"))) {
            Map<String, Object> item = asMap(raw);
            String traceId = asString(item.get("trace_id"));
            if (traceId == null || !traceId.matches("[0-9a-f]{32}")) {
                continue;
            }
            String datasetItemId = asString(item.get("dataset_item_id"));
            Map<String, Object> sample = samples.getOrDefault(datasetItemId, Map.of());
            List<Map<String, Object>> scores = scoreInputs(item);
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("conclusion", item.get("quality_conclusion"));
            metadata.put("execution_status", item.get("status"));
            metadata.put("attempts", item.get("attempts"));
            metadata.put("error_code", item.get("error_code"));
            metadata.put("scores", scores(item));

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("dataset_item_id", datasetItemId);
            body.put("trace_id", traceId);
            body.put("name", datasetItemId);
            body.put("input", sample.get("input"));
            body.put("output", item.get("output"));
            // 期望输出：Langfuse 结果页可直接把"应得答案"和"实际输出"并排看
            body.put("expected_output", sample.get("expected_output"));
            // 不传分数，Langfuse 实验对比页就是空的（No scores selected）
            body.put("scores", scores);
            body.put("metadata", metadata);
            items.add(body);
        }
        return items;
    }

    /**
     * 把条目评分转成 Langfuse 能接受的形式：只有数值/布尔，文本类不写。
     *
     * <p>为什么只写数值：Langfuse 的实验对比页按分数名成列、按数值比大小；
     * 把分类硬转成 0/1 会凭空造出"退步"，比不写更糟。
     */
    private List<Map<String, Object>> scoreInputs(Map<String, Object> item) {
        List<Map<String, Object>> scores = new ArrayList<>();
        for (Object raw : asListOfMaps(item.get("evaluations"))) {
            Map<String, Object> evaluation = asMap(raw);
            String name = asString(evaluation.get("evaluator_id"));
            if (name == null || name.isBlank()) {
                continue;
            }
            Object value = evaluation.get("value");
            Map<String, Object> score = new LinkedHashMap<>();
            score.put("name", name);
            if (value instanceof Number number) {
                score.put("value", number.doubleValue());
            } else if (value instanceof Boolean flag) {
                score.put("value", flag ? 1.0 : 0.0);
                score.put("data_type", "BOOLEAN");
            } else {
                continue;
            }
            if (evaluation.get("comment") != null) {
                score.put("comment", String.valueOf(evaluation.get("comment")));
            }
            scores.add(score);
        }
        return scores;
    }

    private Map<String, Object> scores(Map<String, Object> item) {
        Map<String, Object> scores = new LinkedHashMap<>();
        for (Object raw : asListOfMaps(item.get("evaluations"))) {
            Map<String, Object> evaluation = asMap(raw);
            scores.put(asString(evaluation.get("evaluator_id")), evaluation.get("value"));
        }
        return scores;
    }

    /** Manifest 里已冻结的数据集样本：同步到 Langfuse 后能从结果页回看原题与期望输出。 */
    private Map<String, Map<String, Object>> datasetSamples(String manifestJson) {
        Map<String, Map<String, Object>> samples = new LinkedHashMap<>();
        try {
            Map<String, Object> manifest = mapper.readValue(manifestJson, new TypeReference<LinkedHashMap<String, Object>>() {
            });
            for (Object raw : asListOfMaps(asMap(manifest.get("dataset")).get("items"))) {
                Map<String, Object> item = asMap(raw);
                Map<String, Object> sample = new LinkedHashMap<>();
                sample.put("input", item.get("input"));
                sample.put("expected_output", item.get("expected_output"));
                samples.put(asString(item.get("id")), sample);
            }
        } catch (Exception e) {
            // 样本缺失不影响同步：只是结果页看不到原题
            log.debug("解析数据集样本失败: {}", e.getMessage());
        }
        return samples;
    }

    private Map<String, Object> view(
            LaunchRepository.LaunchRow launch,
            String runId,
            String runPath,
            String syncMode,
            String experimentId,
            String unsupportedReason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("launch_id", launch.id());
        body.put("run_id", runId);
        body.put("run_path", runPath);
        body.put("experiment_id", experimentId);
        LangfuseLinkService.Links resolved = links.linksFor(launch.langfuseBaseUrl(), launch.langfuseProjectId());
        if (resolved == null) {
            body.put("experiment_url", null);
            body.put("baseline_experiment_id", null);
        } else {
            // 带 baseline 的链接打开就是"本轮 vs 固化基线"的对比视图，不用在 Langfuse 里再手选
            String baselineExperimentId =
                    baselines.baselineExperimentId(launch.agentId(), launch.environment());
            Map<String, Object> block =
                    resolved.block(launch.datasetId(), runPath, syncMode, experimentId, baselineExperimentId);
            body.put("experiment_url", block.get("experiment_url"));
            body.put("baseline_experiment_id", block.get("baseline_experiment_id"));
        }
        body.put("sync_mode", syncMode);
        if (unsupportedReason != null) {
            body.put("unsupported_reason", unsupportedReason);
        }
        return body;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asListOfMaps(Object value) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object raw : list) {
                if (raw instanceof Map<?, ?> map) {
                    rows.add((Map<String, Object>) map);
                }
            }
        }
        return rows;
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
