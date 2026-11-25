package com.argus.execution;

import com.argus.execution.AgentInvoker.AttemptOutcome;
import com.argus.execution.AgentInvoker.Outcome;
import com.argus.execution.AgentInvoker.Profile;
import com.argus.launch.LaunchRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 租约队列的执行者。
 *
 * <p>循环做三件事：回收过期租约、抢占待执行项、把已完成的 Launch 收口。
 * 抢占与写回都用条件更新，所以：
 * <ul>
 *   <li>多实例同时跑，只有抢到租约的那一个会执行；</li>
 *   <li>进程崩溃后租约过期，另一实例（或重启后的自己）会接管；</li>
 *   <li>过期 worker 即使后来跑完，也因租约不符而写不回结果。</li>
 * </ul>
 *
 * <p>这就是"不丢任务、不串尝试"的实现方式，不依赖 Redis 或第二个调度系统。
 */
@Component
public class ExecutionWorker {

    private static final Logger log = LoggerFactory.getLogger(ExecutionWorker.class);

    private final ExecutionRepository executions;
    private final LaunchRepository launches;
    private final AgentInvoker invoker;
    private final LaunchScoringService scoring;
    private final LangfuseSyncService langfuseSync;
    private final ObjectMapper mapper;

    private final boolean enabled;
    private final int leaseSeconds;
    private final int concurrency;
    private final int batch;

    private final String workerId = "worker-" + UUID.randomUUID().toString().substring(0, 8);
    private final AtomicInteger inFlight = new AtomicInteger();
    private final ExecutorService pool;
    /** Manifest 不可变，按 launch 缓存解析结果；数量受"本进程执行过的 Launch 数"约束。 */
    private final Map<String, Profile> plans = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> manifests = new ConcurrentHashMap<>();

    public ExecutionWorker(
            ExecutionRepository executions,
            LaunchRepository launches,
            AgentInvoker invoker,
            LaunchScoringService scoring,
            LangfuseSyncService langfuseSync,
            ObjectMapper mapper,
            @Value("${argus.worker.enabled:true}") boolean enabled,
            @Value("${argus.worker.lease-seconds:120}") int leaseSeconds,
            @Value("${argus.worker.concurrency:4}") int concurrency,
            @Value("${argus.worker.batch:8}") int batch) {
        this.executions = executions;
        this.launches = launches;
        this.invoker = invoker;
        this.scoring = scoring;
        this.langfuseSync = langfuseSync;
        this.mapper = mapper;
        this.enabled = enabled;
        this.leaseSeconds = Math.max(30, leaseSeconds);
        this.concurrency = Math.max(1, concurrency);
        this.batch = Math.max(1, batch);
        this.pool = Executors.newFixedThreadPool(this.concurrency, runnable -> {
            Thread thread = new Thread(runnable, workerId + "-exec");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    void shutdown() {
        pool.shutdownNow();
    }

    @Scheduled(
            fixedDelayString = "${argus.worker.poll-interval-ms:1000}",
            initialDelayString = "${argus.worker.initial-delay-ms:500}")
    public void poll() {
        if (!enabled) {
            return;
        }
        try {
            int recovered = executions.recoverExpired();
            if (recovered > 0) {
                log.warn("回收 {} 条过期租约（worker 崩溃或超时）", recovered);
            }

            int free = concurrency - inFlight.get();
            if (free > 0) {
                List<ExecutionRepository.ItemRow> claimed =
                        executions.claim(workerId, Math.min(free, batch), leaseSeconds);
                for (ExecutionRepository.ItemRow item : claimed) {
                    executions.markRunning(item.launchId());
                    inFlight.incrementAndGet();
                    pool.submit(() -> {
                        try {
                            runItem(item);
                        } finally {
                            inFlight.decrementAndGet();
                        }
                    });
                }
            }
            finalizeLaunches();
        } catch (Exception e) {
            // 调度线程不能因为单次异常停摆：记日志，下一轮继续。
            log.error("执行轮询失败", e);
        }
    }

    private void runItem(ExecutionRepository.ItemRow item) {
        int generation = executions.generationOf(item.launchId()).orElse(0);
        Profile profile = plans.computeIfAbsent(item.launchId(), this::loadProfile);

        JsonNode input;
        try {
            input = mapper.readTree(readInput(item));
        } catch (Exception e) {
            finish(item, "failed", 0, AgentInvoker.CODE_REQUEST_BUILD, "Dataset input 不可解析", null, null, null);
            return;
        }

        Outcome outcome = invoker.invoke(
                profile, input, new AgentInvoker.ItemContext(item.launchId(), item.id(), item.datasetItemId()));
        for (AttemptOutcome attempt : outcome.attempts()) {
            executions.insertAttempt(new ExecutionRepository.AttemptRow(
                    UUID.randomUUID().toString(),
                    item.id(),
                    attempt.attemptNo(),
                    attempt.status(),
                    attempt.httpStatus(),
                    attempt.errorCode(),
                    attempt.durationMs(),
                    attempt.traceparent(),
                    attempt.startedAt(),
                    attempt.finishedAt()));
        }

        // 取消或重启产生了新代际：结果丢弃，只记 cancelled（不谎报成功/失败）。
        int currentGeneration = executions.generationOf(item.launchId()).orElse(generation);
        String currentStatus = executions.statusOf(item.launchId()).orElse("RUNNING");
        if (currentGeneration != generation
                || "CANCELLING".equals(currentStatus)
                || "CANCELLED".equals(currentStatus)) {
            finish(item, "cancelled", outcome.attempts().size(), null, null, null, outcome.traceId(), null);
            return;
        }

        String outputJson = null;
        if (outcome.success() && outcome.output() != null) {
            try {
                outputJson = mapper.writeValueAsString(outcome.output());
            } catch (Exception ignored) {
                outputJson = null;
            }
        }
        String status = outcome.success()
                ? "succeeded"
                : (AgentInvoker.CODE_TIMEOUT.equals(outcome.errorCode()) ? "timed_out" : "failed");
        int written = finish(
                item,
                status,
                outcome.attempts().size(),
                outcome.errorCode(),
                truncate(outcome.errorMessage(), 1900),
                outputJson,
                outcome.traceId(),
                outcome.durationMs());

        // 只在"结果确实写回成功"时评分：租约失效的结果已被丢弃，评分它等于给假证据。
        if (written > 0 && "succeeded".equals(status) && outputJson != null) {
            try {
                scoring.scoreItem(
                        item.launchId(), item.datasetItemId(), mapper.readTree(outputJson), manifestOf(item.launchId()));
            } catch (Exception e) {
                log.warn("条目 {} 评分失败: {}", item.id(), e.getMessage());
            }
        }
    }

    private int finish(
            ExecutionRepository.ItemRow item,
            String status,
            int attempts,
            String errorCode,
            String errorMessage,
            String outputJson,
            String traceId,
            Integer durationMs) {
        int rows = executions.finishItemGuarded(
                item.id(), item.leaseToken(), status, attempts, errorCode, errorMessage,
                outputJson, traceId, durationMs);
        if (rows == 0) {
            // 租约已过期并被他人接管：这次结果作废，但不掩盖事实。
            log.warn("执行项 {} 的租约已失效，丢弃本次结果（可能已被其他 worker 接管）", item.id());
        }
        return rows;
    }

    private void finalizeLaunches() {
        for (String launchId : executions.launchesInProgress()) {
            if (executions.pendingCount(launchId) > 0) {
                continue;
            }
            String status = executions.statusOf(launchId).orElse("RUNNING");
            if ("CANCELLING".equals(status)) {
                executions.finish(launchId, "CANCELLED");
                plans.remove(launchId);
                continue;
            }
            int succeeded = executions.countByStatus(launchId, "succeeded");
            int failed = executions.countByStatus(launchId, "failed") + executions.countByStatus(launchId, "timed_out");
            String aggregate = failed == 0 ? "COMPLETED" : (succeeded == 0 ? "FAILED" : "PARTIAL_FAILED");
            executions.finish(launchId, aggregate);
            try {
                scoring.finalizeLaunch(launchId, manifestOf(launchId));
            } catch (Exception e) {
                // 判定失败不能把已完成的执行改回去；记录后保持结论为 unknown。
                log.error("Launch {} 质量判定失败", launchId, e);
            }
            try {
                // 同步到 Langfuse 是"锦上添花"：失败只记日志，绝不影响已经落库的评测结论。
                langfuseSync.sync(launchId, false);
            } catch (Exception e) {
                log.warn("Launch {} 同步 Langfuse 失败（可稍后手动重试）: {}", launchId, e.getMessage());
            }
            plans.remove(launchId);
            manifests.remove(launchId);
        }
    }

    // ---- Manifest 读取 ----

    private Map<String, Object> manifestOf(String launchId) {
        return manifests.computeIfAbsent(launchId, id -> {
            LaunchRepository.LaunchRow launch = launches
                    .findById(id)
                    .orElseThrow(() -> new IllegalStateException("Launch 不存在: " + id));
            return readManifest(launch.manifestJson());
        });
    }

    private Profile loadProfile(String launchId) {
        Map<String, Object> manifest = manifestOf(launchId);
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
                policy.get("max_retries") instanceof Number number ? number.intValue() : 0,
                agent.get("version") == null ? null : String.valueOf(agent.get("version")),
                Boolean.TRUE.equals(agent.get("is_idempotent")),
                policy.get("rate_limit_per_minute") instanceof Number number ? number.intValue() : 0);
    }

    private String readInput(ExecutionRepository.ItemRow item) {
        Map<String, Object> manifest = manifestOf(item.launchId());
        Object items = asMap(manifest.get("dataset")).get("items");
        if (items instanceof List<?> list) {
            for (Object raw : list) {
                Map<String, Object> row = asMap(raw);
                if (item.datasetItemId().equals(String.valueOf(row.get("id")))) {
                    return String.valueOf(writeJson(row.get("input")));
                }
            }
        }
        throw new IllegalStateException("Manifest 中找不到 DatasetItem: " + item.datasetItemId());
    }

    private Map<String, Object> readManifest(String json) {
        try {
            return mapper.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {
            });
        } catch (Exception e) {
            throw new IllegalStateException("Manifest 不可解析", e);
        }
    }

    private String writeJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("input 序列化失败", e);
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

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
