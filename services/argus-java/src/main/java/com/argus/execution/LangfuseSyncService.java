package com.argus.execution;

import com.argus.bridge.LangfuseBridgeClient;
import com.argus.bridge.LangfuseLinkService;
import com.argus.bridge.model.DatasetRunSync;
import com.argus.common.ApiException;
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
    private final ObjectMapper mapper;
    private final boolean enabled;

    public LangfuseSyncService(
            LaunchRepository launches,
            LaunchExecutionService execution,
            LangfuseBridgeClient bridge,
            LangfuseLinkService links,
            ObjectMapper mapper,
            @Value("${argus.langfuse.sync-enabled:true}") boolean enabled) {
        this.launches = launches;
        this.execution = execution;
        this.bridge = bridge;
        this.links = links;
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
        if (!force) {
            var existing = launches.langfuseRun(launchId);
            // 只有真的拿到 run 才算"已同步"；TRACES_ONLY 时允许再试（自建 v3 可能后来升级/恢复）
            if (existing.isPresent() && existing.get().runId() != null && !existing.get().runId().isBlank()) {
                Map<String, Object> body = view(
                        launchId, existing.get().runId(), existing.get().runPath(), existing.get().syncMode(), null);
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
            result = bridge.syncDatasetRun(payload);
        } catch (RuntimeException e) {
            log.warn("Langfuse 同步失败 launch={}: {}", launchId, e.getMessage());
            throw new ApiException(502, "LANGFUSE_SYNC_FAILED", "同步到 Langfuse 失败: " + e.getMessage());
        }

        boolean hasRun = result.runId() != null && !result.runId().isBlank();
        String mode = hasRun ? "DATASET_RUN" : (result.syncMode() == null ? "TRACES_ONLY" : result.syncMode());
        launches.updateLangfuseRun(launchId, hasRun ? result.runId() : null,
                hasRun ? result.runUrlPath() : null, mode);
        Map<String, Object> body = view(
                launchId, result.runId(), result.runUrlPath(), mode, result.unsupportedReason());
        body.put("experiment_sync", mode);
        body.put("reused", false);
        body.put("items_linked", result.itemsLinked());
        body.put("items_skipped", result.itemsSkipped());
        body.put("items_failed", result.itemsFailed());
        body.put("traces", result.traces());
        return body;
    }

    /** 组装条目：没有 trace_id 的条目无法挂到 run 上，直接略过（不伪造）。 */
    private List<Map<String, Object>> buildItems(LaunchRepository.LaunchRow launch, Map<String, Object> status) {
        Map<String, Object> datasetInputs = datasetInputs(launch.manifestJson());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Object raw : asListOfMaps(status.get("items"))) {
            Map<String, Object> item = asMap(raw);
            String traceId = asString(item.get("trace_id"));
            if (traceId == null || !traceId.matches("[0-9a-f]{32}")) {
                continue;
            }
            String datasetItemId = asString(item.get("dataset_item_id"));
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
            body.put("input", datasetInputs.get(datasetItemId));
            body.put("output", item.get("output"));
            body.put("metadata", metadata);
            items.add(body);
        }
        return items;
    }

    private Map<String, Object> scores(Map<String, Object> item) {
        Map<String, Object> scores = new LinkedHashMap<>();
        for (Object raw : asListOfMaps(item.get("evaluations"))) {
            Map<String, Object> evaluation = asMap(raw);
            scores.put(asString(evaluation.get("evaluator_id")), evaluation.get("value"));
        }
        return scores;
    }

    /** Manifest 里已冻结的数据集条目输入：同步到 Langfuse 后能从 run 页回看原题。 */
    private Map<String, Object> datasetInputs(String manifestJson) {
        Map<String, Object> inputs = new LinkedHashMap<>();
        try {
            Map<String, Object> manifest = mapper.readValue(manifestJson, new TypeReference<LinkedHashMap<String, Object>>() {
            });
            for (Object raw : asListOfMaps(asMap(manifest.get("dataset")).get("items"))) {
                Map<String, Object> item = asMap(raw);
                inputs.put(asString(item.get("id")), item.get("input"));
            }
        } catch (Exception e) {
            // 输入缺失不影响同步：只是 run 页看不到原题
            log.debug("解析数据集输入失败: {}", e.getMessage());
        }
        return inputs;
    }

    private Map<String, Object> view(
            String launchId, String runId, String runPath, String syncMode, String unsupportedReason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("launch_id", launchId);
        body.put("run_id", runId);
        body.put("run_path", runPath);
        LangfuseLinkService.Links resolved = links.links();
        boolean hasPath = runPath != null && !runPath.isBlank();
        body.put("experiment_url", resolved == null || !hasPath ? null : resolved.baseUrl() + runPath);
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
