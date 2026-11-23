package com.argus.execution;

import com.argus.common.ApiException;
import com.argus.execution.AgentInvoker.AttemptOutcome;
import com.argus.execution.AgentInvoker.Outcome;
import com.argus.execution.AgentInvoker.Profile;
import com.argus.launch.LaunchRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;

/**
 * 执行编排：把冻结的 Launch 变成一组对 Agent 的真实调用。
 *
 * <p>三条不能让步的语义：
 * <ol>
 *   <li><b>重试不增样本</b>：一个 DatasetItem 只有一条逻辑执行，重试只增加 Attempt；</li>
 *   <li><b>取消隔离迟到结果</b>：取消时代际 +1，旧代际的任务即使成功也不写回；</li>
 *   <li><b>只执行冻结过的内容</b>：请求映射、超时、并发全部读自 Manifest，不读"最新配置"。</li>
 * </ol>
 *
 * <p>本阶段刻意**不做**的事：评分、质量结论、Langfuse 投影。先把"调得通、调得准、可取消"
 * 做扎实，再往上叠判定。
 */
@Service
public class LaunchExecutionService {

    private final LaunchRepository launches;
    private final ExecutionRepository executions;
    private final AgentInvoker invoker;
    private final ObjectMapper mapper;

    public LaunchExecutionService(
            LaunchRepository launches,
            ExecutionRepository executions,
            AgentInvoker invoker,
            ObjectMapper mapper) {
        this.launches = launches;
        this.executions = executions;
        this.invoker = invoker;
        this.mapper = mapper;
    }

    @PreDestroy
    void shutdown() {
        // 执行线程已随请求结束；这里不需要全局池，仅保留钩子便于将来加优雅停机。
    }

    /** 触发执行。CAS 成功才会真正开始，重复触发得到 409。 */
    public Map<String, Object> execute(String launchId) {
        LaunchRepository.LaunchRow launch = launches
                .findById(launchId)
                .orElseThrow(() -> ApiException.notFound("LAUNCH_NOT_FOUND", "Launch 不存在: " + launchId));
        if (!"FROZEN".equals(launch.status())) {
            throw ApiException.conflict(
                    "LAUNCH_NOT_EXECUTABLE", "只有 FROZEN 状态可以执行，当前为 " + launch.status());
        }
        if (executions.tryStart(launchId) == 0) {
            throw ApiException.conflict("LAUNCH_ALREADY_STARTED", "该 Launch 已被其他请求启动");
        }

        Map<String, Object> manifest = readManifest(launch.manifestJson());
        List<Map<String, Object>> items = datasetItems(manifest);
        executions.deleteItems(launchId);
        for (Map<String, Object> item : items) {
            executions.insertItem(new ExecutionRepository.ItemRow(
                    UUID.randomUUID().toString(),
                    launchId,
                    String.valueOf(item.get("id")),
                    "pending",
                    0,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null));
        }

        Thread worker = new Thread(() -> runLaunch(launchId, manifest, items), "launch-" + launchId);
        worker.setDaemon(true);
        worker.start();

        return Map.of(
                "launch_id", launchId,
                "status", "RUNNING",
                "items", items.size(),
                "max_concurrency", intOf(manifest, "execution_policy", "max_concurrency", 4));
    }

    /** 取消：只做状态迁移与代际递增，不强杀线程——飞行中的请求会在写入前被丢弃。 */
    public Map<String, Object> cancel(String launchId) {
        int updated = executions.requestCancel(launchId);
        if (updated == 0) {
            String status = executions.statusOf(launchId).orElseThrow(
                    () -> ApiException.notFound("LAUNCH_NOT_FOUND", "Launch 不存在: " + launchId));
            throw ApiException.conflict("LAUNCH_NOT_CANCELLABLE", "当前状态不可取消: " + status);
        }
        return Map.of(
                "launch_id", launchId,
                "status", executions.statusOf(launchId).orElse("CANCELLING"));
    }

    /** 执行现状：状态、逐条结果、尝试次数。 */
    public Map<String, Object> status(String launchId) {
        String launchStatus = executions.statusOf(launchId).orElseThrow(
                () -> ApiException.notFound("LAUNCH_NOT_FOUND", "Launch 不存在: " + launchId));
        List<ExecutionRepository.ItemRow> rows = executions.itemsOf(launchId);
        List<Map<String, Object>> items = new ArrayList<>();
        for (ExecutionRepository.ItemRow row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("dataset_item_id", row.datasetItemId());
            item.put("status", row.status());
            item.put("attempts", row.attemptCount());
            item.put("error_code", row.errorCode());
            item.put("error_message", row.errorMessage());
            item.put("duration_ms", row.durationMs());
            item.put("trace_id", row.traceId());
            item.put("output", row.outputJson() == null ? null : readJson(row.outputJson()));
            items.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("launch_id", launchId);
        result.put("status", launchStatus);
        result.put("items", items);
        result.put("succeeded", executions.countByStatus(launchId, "succeeded"));
        result.put("failed", executions.countByStatus(launchId, "failed")
                + executions.countByStatus(launchId, "timed_out"));
        result.put("cancelled", executions.countByStatus(launchId, "cancelled"));
        return result;
    }

    // ---- 执行主体 ----

    private void runLaunch(String launchId, Map<String, Object> manifest, List<Map<String, Object>> items) {
        Profile profile = profile(manifest);
        int concurrency = Math.max(1, intOf(manifest, "execution_policy", "max_concurrency", 4));
        int generation = executions.generationOf(launchId).orElse(0);

        // 一次读出 dataset_item_id → execution_item_id 映射，避免每条任务都查一遍。
        Map<String, String> itemIds = new LinkedHashMap<>();
        executions.itemsOf(launchId).forEach(row -> itemIds.put(row.datasetItemId(), row.id()));

        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        try {
            for (Map<String, Object> item : items) {
                pool.submit(() -> runItem(launchId, generation, profile, item, itemIds));
            }
            pool.shutdown();
            pool.awaitTermination(6, TimeUnit.HOURS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            pool.shutdownNow();
        }

        String status = executions.statusOf(launchId).orElse("FAILED");
        if ("CANCELLING".equals(status)) {
            executions.finish(launchId, "CANCELLED");
            return;
        }
        executions.finish(launchId, aggregate(launchId));
    }

    private void runItem(
            String launchId, int generation, Profile profile, Map<String, Object> item, Map<String, String> itemIds) {
        String itemId = itemIds.get(String.valueOf(item.get("id")));
        if (itemId == null) {
            return;
        }
        executions.markItemRunning(itemId);

        JsonNode input = mapper.valueToTree(item.get("input"));
        Outcome outcome = invoker.invoke(profile, input);

        for (AttemptOutcome attempt : outcome.attempts()) {
            executions.insertAttempt(new ExecutionRepository.AttemptRow(
                    UUID.randomUUID().toString(),
                    itemId,
                    attempt.attemptNo(),
                    attempt.status(),
                    attempt.httpStatus(),
                    attempt.errorCode(),
                    attempt.durationMs(),
                    attempt.traceparent(),
                    attempt.startedAt(),
                    attempt.finishedAt()));
        }

        // 取消或重启产生了新代际：丢弃这次的结果，只标记为已取消。
        int currentGeneration = executions.generationOf(launchId).orElse(generation);
        String currentStatus = executions.statusOf(launchId).orElse("RUNNING");
        if (currentGeneration != generation || "CANCELLING".equals(currentStatus) || "CANCELLED".equals(currentStatus)) {
            executions.markItemCancelled(itemId);
            return;
        }

        String outputJson = null;
        if (outcome.success() && outcome.output() != null) {
            try {
                outputJson = mapper.writeValueAsString(outcome.output());
            } catch (Exception e) {
                outputJson = null;
            }
        }
        executions.finishItem(
                itemId,
                outcome.success() ? "succeeded" : ("TIMEOUT".equals(outcome.errorCode()) ? "timed_out" : "failed"),
                outcome.attempts().size(),
                outcome.errorCode(),
                truncate(outcome.errorMessage(), 1900),
                outputJson,
                outcome.traceId(),
                outcome.durationMs());
    }

    private String aggregate(String launchId) {
        int succeeded = executions.countByStatus(launchId, "succeeded");
        int failed = executions.countByStatus(launchId, "failed") + executions.countByStatus(launchId, "timed_out");
        if (failed == 0) {
            return "COMPLETED";
        }
        return succeeded == 0 ? "FAILED" : "PARTIAL_FAILED";
    }

    // ---- Manifest 读取（只读冻结内容） ----

    private Profile profile(Map<String, Object> manifest) {
        Map<String, Object> agent = asMap(manifest.get("agent"));
        Map<String, Object> policy = asMap(manifest.get("execution_policy"));
        Map<String, String> mapping = new LinkedHashMap<>();
        asMap(agent.get("request_mapping")).forEach((key, value) -> mapping.put(key, String.valueOf(value)));
        return new Profile(
                String.valueOf(agent.get("endpoint")),
                String.valueOf(agent.getOrDefault("method", "POST")),
                mapping,
                asMap(agent.get("response_mapping")),
                agent.get("credential_id") == null ? null : String.valueOf(agent.get("credential_id")),
                agent.get("http_auth") == null ? null : asMap(agent.get("http_auth")),
                asListOfMaps(agent.get("http_headers")),
                policy.get("timeout_seconds") instanceof Number number ? number.doubleValue() : 30.0,
                policy.get("max_retries") instanceof Number number ? number.intValue() : 0);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> datasetItems(Map<String, Object> manifest) {
        Map<String, Object> dataset = asMap(manifest.get("dataset"));
        Object items = dataset.get("items");
        if (!(items instanceof List<?> list)) {
            return List.of();
        }
        return (List<Map<String, Object>>) list;
    }

    private Map<String, Object> readManifest(String json) {
        try {
            return mapper.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {
            });
        } catch (Exception e) {
            throw new IllegalStateException("Manifest 不可解析", e);
        }
    }

    private Object readJson(String json) {
        try {
            return mapper.readValue(json, Object.class);
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asListOfMaps(Object value) {
        return value instanceof List ? (List<Map<String, Object>>) value : List.of();
    }

    private static int intOf(Map<String, Object> manifest, String section, String key, int fallback) {
        Object value = asMap(manifest.get(section)).get(key);
        return value instanceof Number number ? number.intValue() : fallback;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** 便于测试断言执行时间戳来源一致。 */
    static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }
}
