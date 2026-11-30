package com.argus.execution;

import com.argus.common.ApiException;
import com.argus.evaluation.QualityJudge;
import com.argus.evaluation.QualityRule;
import com.argus.evaluation.TypedEvaluationResult;
import com.argus.launch.LaunchRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 执行编排的"入口半部"：把 Launch 变成队列里的待执行项，以及查询/取消。
 *
 * <p>真正调用 Agent 的部分在 {@link ExecutionWorker}：接口只负责入队，不占用 HTTP 线程。
 * 这样进程重启后任务仍在库里，并由租约回收器接管——这是 P3-b 的核心。
 */
@Service
public class LaunchExecutionService {

    private final LaunchRepository launches;
    private final ExecutionRepository executions;
    private final EvaluationRepository evaluations;
    private final QualityJudge judge;
    private final LaunchScoringService scoring;
    private final ObjectMapper mapper;

    public LaunchExecutionService(
            LaunchRepository launches,
            ExecutionRepository executions,
            EvaluationRepository evaluations,
            QualityJudge judge,
            LaunchScoringService scoring,
            ObjectMapper mapper) {
        this.launches = launches;
        this.executions = executions;
        this.evaluations = evaluations;
        this.judge = judge;
        this.scoring = scoring;
        this.mapper = mapper;
    }

    /** 入队。CAS 成功才会写入条目，重复触发得到 409。 */
    public Map<String, Object> execute(String launchId) {
        LaunchRepository.LaunchRow launch = launches
                .findById(launchId)
                .orElseThrow(() -> ApiException.notFound("LAUNCH_NOT_FOUND", "Launch 不存在: " + launchId));
        if (!"FROZEN".equals(launch.status())) {
            throw ApiException.conflict(
                    "LAUNCH_NOT_EXECUTABLE", "只有 FROZEN 状态可以执行，当前为 " + launch.status());
        }
        if (executions.tryEnqueue(launchId) == 0) {
            throw ApiException.conflict("LAUNCH_ALREADY_STARTED", "该 Launch 已被其他请求启动");
        }

        List<Map<String, Object>> items = datasetItems(readManifest(launch.manifestJson()));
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
                    null,
                    null,
                    null,
                    null));
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("launch_id", launchId);
        result.put("status", "QUEUED");
        result.put("items", items.size());
        return result;
    }

    /**
     * 只重跑失败项：成功条目与它们的评分原样保留，不重调 Agent。
     *
     * <p>允许的起点只有终态（COMPLETED / FAILED / PARTIAL_FAILED）——CANCELLED 属于"主动终止"，
     * 需要的是恢复而不是重跑，语义不同，不能混用一个入口。
     *
     * <p>整个操作在一个事务里：终态 → QUEUED、清旧评分、失败项重置为 pending，
     * 三者要么都生效，要么都不生效。否则会出现"任务已重入队但失败项还没重置"的空跑，
     * 或"评分已删但没重跑"的证据缺失。
     */
    @Transactional
    public Map<String, Object> retryFailed(String launchId) {
        launches.findById(launchId).orElseThrow(
                () -> ApiException.notFound("LAUNCH_NOT_FOUND", "Launch 不存在: " + launchId));

        int failed = executions.countByStatus(launchId, "failed")
                + executions.countByStatus(launchId, "timed_out");
        if (failed == 0) {
            throw ApiException.conflict("NO_FAILED_ITEMS", "该 Launch 没有失败条目可重跑");
        }
        if (executions.requeueLaunch(launchId) == 0) {
            String status = executions.statusOf(launchId).orElse("UNKNOWN");
            throw ApiException.conflict(
                    "LAUNCH_NOT_RETRYABLE", "只有已完成/失败/部分失败的 Launch 可以重跑失败项，当前为 " + status);
        }
        int cleared = evaluations.deleteForFailedItems(launchId);
        int requeued = executions.requeueFailedItems(launchId);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("launch_id", launchId);
        result.put("status", "QUEUED");
        result.put("items", requeued);
        result.put("cleared_evaluations", cleared);
        return result;
    }

    /**
     * 恢复被取消的一轮：接着跑没跑完的部分，成功条目与评分保留。
     *
     * <p>分两种情形，语义不同，不能混用一个入口：
     * <ul>
     *   <li>有 cancelled 条目（执行过再取消）→ QUEUED，只把这些条目重置为 pending；</li>
     *   <li>没有任何条目（冻结后直接取消）→ 回到 FROZEN，让用户重新发起执行，
     *       而不是凭空入队一个空任务。</li>
     * </ul>
     * 与 retry-failed 的区别是起点：那是终态重跑失败项，这是取消后的续跑。
     */
    @Transactional
    public Map<String, Object> resume(String launchId) {
        launches.findById(launchId).orElseThrow(
                () -> ApiException.notFound("LAUNCH_NOT_FOUND", "Launch 不存在: " + launchId));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("launch_id", launchId);

        int cancelled = executions.countByStatus(launchId, "cancelled");
        if (cancelled == 0) {
            // 没有任何执行条目：恢复到可执行，而不是入队一个取不到条目的空任务。
            if (executions.restoreToFrozen(launchId) == 0) {
                throw ApiException.conflict(
                        "LAUNCH_NOT_RESUMABLE", "只有已取消的 Launch 可以恢复，当前状态已变化，请刷新后重试");
            }
            result.put("status", "FROZEN");
            result.put("items", 0);
            result.put("cleared_evaluations", 0);
            return result;
        }

        if (executions.resumeLaunch(launchId) == 0) {
            String status = executions.statusOf(launchId).orElse("UNKNOWN");
            throw ApiException.conflict(
                    "LAUNCH_NOT_RESUMABLE", "只有已取消的 Launch 可以恢复，当前为 " + status);
        }
        int cleared = evaluations.deleteForCancelledItems(launchId);
        int requeued = executions.requeueCancelledItems(launchId);

        result.put("status", "QUEUED");
        result.put("items", requeued);
        result.put("cleared_evaluations", cleared);
        return result;
    }

    /**
     * 只重评不重调：复用已落库的输出重新评分并重算结论，不调用 Agent、不改执行状态。
     *
     * <p>典型用途：评测器实现或策略口径修正后，对历史轮次重算证据——
     * 若此时重调 Agent，得到的就不再是同一次执行的可比结果了。
     *
     * <p>整个操作在一个事务里：清旧评分 → 重评 → 重算结论。中途失败整体回滚，旧证据不丢。
     */
    @Transactional
    public Map<String, Object> reevaluate(String launchId) {
        LaunchRepository.LaunchRow launch = launches.findById(launchId).orElseThrow(
                () -> ApiException.notFound("LAUNCH_NOT_FOUND", "Launch 不存在: " + launchId));
        String status = executions.statusOf(launchId).orElse(launch.status());
        if (!List.of("COMPLETED", "PARTIAL_FAILED").contains(status)) {
            throw ApiException.conflict(
                    "LAUNCH_NOT_REEVALUATABLE", "只有已完成/部分失败的 Launch 可以重评，当前为 " + status);
        }
        if (executions.countByStatus(launchId, "succeeded") == 0) {
            throw ApiException.conflict("NO_SUCCEEDED_ITEMS", "该 Launch 没有成功条目可重评");
        }

        // 先清后插：唯一约束下不能就地覆盖，且避免旧值类型/注释残留。
        evaluations.deleteByLaunch(launchId);
        int evaluated = scoring.reevaluate(launchId, readManifest(launch.manifestJson()));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("launch_id", launchId);
        result.put("status", status);
        result.put("evaluated_items", evaluated);
        result.put("evaluations", evaluations.countByLaunch(launchId));
        return result;
    }

    /**
     * 取消：FROZEN/QUEUED 直接 CANCELLED；RUNNING 转 CANCELLING 并递增代际。
     * 不做线程中断——飞行中的请求会在写回前被租约/代际校验丢弃。
     */
    public Map<String, Object> cancel(String launchId) {
        int updated = executions.requestCancel(launchId);
        if (updated == 0) {
            String status = executions.statusOf(launchId).orElseThrow(
                    () -> ApiException.notFound("LAUNCH_NOT_FOUND", "Launch 不存在: " + launchId));
            throw ApiException.conflict("LAUNCH_NOT_CANCELLABLE", "当前状态不可取消: " + status);
        }
        executions.cancelPendingItems(launchId);
        return Map.of(
                "launch_id", launchId,
                "status", executions.statusOf(launchId).orElse("CANCELLING"));
    }

    /** 执行现状：逐条状态、尝试次数、trace 与错误码。 */
    public Map<String, Object> status(String launchId) {
        LaunchRepository.LaunchRow launch = launches.findById(launchId).orElseThrow(
                () -> ApiException.notFound("LAUNCH_NOT_FOUND", "Launch 不存在: " + launchId));
        String launchStatus = executions.statusOf(launchId).orElse(launch.status());
        Map<String, List<EvaluationRepository.ResultRow>> scoresByItem = evaluations.byItem(launchId);
        List<QualityRule> rules = rulesOf(launch);
        List<Map<String, Object>> items = new ArrayList<>();
        for (ExecutionRepository.ItemRow row : executions.itemsOf(launchId)) {
            Map<String, Object> item = new LinkedHashMap<>();
            // 执行项 id：Langfuse 的分数 id 要按它派生，保证重试同步落回同一条分数
            item.put("item_id", row.id());
            item.put("dataset_item_id", row.datasetItemId());
            item.put("status", row.status());
            item.put("attempts", row.attemptCount());
            item.put("error_code", row.errorCode());
            item.put("error_message", row.errorMessage());
            item.put("duration_ms", row.durationMs());
            item.put("trace_id", row.traceId());
            item.put("worker_id", row.workerId());
            item.put("output", row.outputJson() == null ? null : readJson(row.outputJson()));
            List<EvaluationRepository.ResultRow> itemScores =
                    scoresByItem.getOrDefault(row.datasetItemId(), List.of());
            item.put("quality_conclusion", itemConclusion(row.datasetItemId(), itemScores, rules));
            item.put("evaluations", itemScores.stream()
                    .map(score -> {
                        Map<String, Object> entry = new LinkedHashMap<>();
                        entry.put("evaluator_id", score.evaluatorId());
                        entry.put("value_type", score.valueType());
                        entry.put("value", score.numericValue() != null
                                ? score.numericValue()
                                : score.booleanValue() != null ? score.booleanValue() : score.textValue());
                        entry.put("comment", score.comment());
                        return entry;
                    })
                    .toList());
            items.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("launch_id", launchId);
        // 对比页与详情页都要用这两项定位"这是哪个 agent 在哪个数据集上的一轮"
        result.put("agent_id", launch.agentId());
        result.put("agent_version", launch.agentVersion());
        result.put("dataset_name", launch.datasetName());
        result.put("dataset_id", launch.datasetId());
        result.put("snapshot_digest", launch.snapshotDigest());
        result.put("environment", launch.environment());
        // 本轮绑定的 Langfuse（非密文标识）：前端据此拼深链，不再依赖 A 的全局配置。
        result.put("langfuse_base_url", launch.langfuseBaseUrl());
        result.put("langfuse_project_id", launch.langfuseProjectId());
        result.put("langfuse_bound", launch.langfuseCiphertext() != null);
        result.put("status", launchStatus);
        result.put("items", items);
        result.put("succeeded", executions.countByStatus(launchId, "succeeded"));
        result.put("failed", executions.countByStatus(launchId, "failed")
                + executions.countByStatus(launchId, "timed_out"));
        result.put("cancelled", executions.countByStatus(launchId, "cancelled"));
        result.put("pending", executions.countByStatus(launchId, "pending"));
        result.put("evaluation_count", evaluations.countByLaunch(launchId));
        result.put("quality_conclusion", launch.qualityConclusion());
        launches.langfuseRun(launchId).ifPresent(run -> {
            result.put("langfuse_run_id", run.runId());
            result.put("langfuse_run_path", run.runPath());
            result.put("langfuse_sync_mode", run.syncMode());
            result.put("langfuse_experiment_id", run.experimentId());
        });
        result.put("quality_decision", launches.qualityDecisionOf(launchId)
                .map(this::readJson)
                .orElse(null));
        return result;
    }

    @SuppressWarnings("unchecked")
    /**
     * 条目级结论：由「已落库的评分 + 冻结策略」确定性重算，不额外落库。
     *
     * <p>可以重算是因为策略冻结在 Manifest 里、评分不可变；重算还能保证
     * "结论"永远与"证据"同源，不会出现历史结论与被改过的明细不一致。
     */
    private String itemConclusion(
            String datasetItemId, List<EvaluationRepository.ResultRow> scores, List<QualityRule> rules) {
        if (rules.isEmpty()) {
            return QualityJudge.UNKNOWN;
        }
        Map<String, TypedEvaluationResult> typed = new LinkedHashMap<>();
        for (EvaluationRepository.ResultRow score : scores) {
            String id = score.evaluatorId();
            String type = score.valueType() == null ? "" : score.valueType().toUpperCase(java.util.Locale.ROOT);
            typed.put(id, switch (type) {
                case TypedEvaluationResult.NUMERIC -> TypedEvaluationResult.numeric(
                        id, score.numericValue() == null ? Double.NaN : score.numericValue(), score.comment());
                case TypedEvaluationResult.BOOLEAN -> TypedEvaluationResult.bool(
                        id, Boolean.TRUE.equals(score.booleanValue()), score.comment());
                case TypedEvaluationResult.CATEGORICAL -> TypedEvaluationResult.categorical(
                        id, score.textValue(), score.comment());
                default -> TypedEvaluationResult.text(id, score.textValue(), score.comment());
            });
        }
        return judge.decideItem(datasetItemId, rules, typed).conclusion();
    }

    private List<QualityRule> rulesOf(LaunchRepository.LaunchRow launch) {
        Map<String, Object> manifest = readManifest(launch.manifestJson());
        Object policy = manifest.get("quality_policy");
        if (!(policy instanceof Map<?, ?> map)) {
            return List.of();
        }
        Object rules = map.get("rules");
        if (!(rules instanceof List<?> list)) {
            return List.of();
        }
        List<QualityRule> parsed = new ArrayList<>();
        for (Object row : list) {
            if (row instanceof Map<?, ?> entry) {
                @SuppressWarnings("unchecked")
                Map<String, Object> typedEntry = (Map<String, Object>) entry;
                parsed.add(QualityRule.fromMap(typedEntry));
            }
        }
        return parsed;
    }

    private List<Map<String, Object>> datasetItems(Map<String, Object> manifest) {
        Object items = ((Map<String, Object>) manifest.get("dataset")).get("items");
        return items instanceof List ? (List<Map<String, Object>>) items : List.of();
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
}
