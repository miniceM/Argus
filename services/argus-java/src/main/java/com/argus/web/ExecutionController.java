package com.argus.web;

import com.argus.bridge.LangfuseLinkService;
import com.argus.execution.BaselineService;
import com.argus.execution.LangfuseSyncService;
import com.argus.execution.LaunchExecutionService;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 执行与取消。
 *
 * <p>执行是异步的：接口只负责启动与状态迁移，进度用 `GET .../execution` 轮询。
 * 这样长任务不会把 HTTP 连接占住，也能在进程重启后由状态表判断"到底跑到哪了"。
 */
@RestController
@RequestMapping("/api/v1/experiment-launches/{launchId}")
public class ExecutionController {

    private final LaunchExecutionService execution;
    private final LangfuseSyncService sync;
    private final LangfuseLinkService links;
    private final BaselineService baselines;

    public ExecutionController(
            LaunchExecutionService execution,
            LangfuseSyncService sync,
            LangfuseLinkService links,
            BaselineService baselines) {
        this.execution = execution;
        this.sync = sync;
        this.links = links;
        this.baselines = baselines;
    }

    @PostMapping("/execute")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> execute(@PathVariable String launchId) {
        return execution.execute(launchId);
    }

    @PostMapping("/cancel")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> cancel(@PathVariable String launchId) {
        return execution.cancel(launchId);
    }

    /**
     * 只重跑失败项：成功条目保留，不重调 Agent。
     *
     * <p>与 `/execute` 分开的原因：从终态重跑不是"再执行一遍"，它必须保留已有成功证据。
     */
    @PostMapping("/retry-failed")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> retryFailed(@PathVariable String launchId) {
        return execution.retryFailed(launchId);
    }

    /**
     * 恢复被取消的一轮：接着跑没跑完的条目，成功条目与评分保留。
     *
     * <p>与 `/retry-failed` 分开：起点是 CANCELLED（主动终止后继续），不是终态重跑失败项。
     * 冻结后直接取消（没有条目）会回到 FROZEN，让用户重新发起执行。
     */
    @PostMapping("/resume")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> resume(@PathVariable String launchId) {
        return execution.resume(launchId);
    }

    /**
     * 只重评不重调：用已落库的输出重跑评分并重算结论，不调用 Agent、不改执行状态。
     *
     * <p>评测器或策略口径修正后用它重算历史证据；重调 Agent 会破坏"同一次执行"的可比性。
     */
    @PostMapping("/reevaluate")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> reevaluate(@PathVariable String launchId) {
        return execution.reevaluate(launchId);
    }

    /**
     * 手动触发 Langfuse 同步（自动同步失败后重试用）。
     *
     * <p>`force=true` 会重新提交条目；v3 下重复条目由 Bridge 记为 skipped，
     * v4 下同一实验的条目是覆盖，都不会重复记账。
     */
    @PostMapping("/langfuse-sync")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> langfuseSync(
            @PathVariable String launchId,
            @RequestParam(name = "force", defaultValue = "false") boolean force) {
        return sync.sync(launchId, force);
    }

    /**
     * 执行详情。
     *
     * <p>顺带附上 Langfuse 深链：`langfuse.dataset_url` 指向本轮数据集，
     * `langfuse.experiment_url` 指向本轮实验（v4），带上基线后就是"与基线对比"的视图；
     * 每条用例的 `trace_url` 指向它自己的 trace。链接取不到（Bridge 未配置/不可用）时
     * 整个块缺省，不影响详情本身——"看不了详情"不该让评测结果接口失败。
     */
    @GetMapping("/execution")
    public Map<String, Object> status(@PathVariable String launchId) {
        Map<String, Object> body = execution.status(launchId);
        // 深链用"本轮绑定的 Langfuse"，不再问 Bridge 全局配置。
        LangfuseLinkService.Links resolved = links.linksFor(
                body.get("langfuse_base_url") == null ? null : String.valueOf(body.get("langfuse_base_url")),
                body.get("langfuse_project_id") == null ? null : String.valueOf(body.get("langfuse_project_id")));
        if (resolved == null) {
            return body;
        }
        String datasetId = body.get("dataset_id") == null ? null : String.valueOf(body.get("dataset_id"));
        String runPath = body.get("langfuse_run_path") == null ? null : String.valueOf(body.get("langfuse_run_path"));
        String syncMode = body.get("langfuse_sync_mode") == null ? null : String.valueOf(body.get("langfuse_sync_mode"));
        String experimentId = body.get("langfuse_experiment_id") == null
                ? null
                : String.valueOf(body.get("langfuse_experiment_id"));
        String baselineExperimentId = baselines.baselineExperimentId(
                String.valueOf(body.get("agent_id")), String.valueOf(body.get("environment")));
        body.put("langfuse", resolved.block(datasetId, runPath, syncMode, experimentId, baselineExperimentId));
        if (body.get("items") instanceof List<?> items) {
            for (Object raw : items) {
                if (raw instanceof Map<?, ?> map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> item = (Map<String, Object>) map;
                    Object traceId = item.get("trace_id");
                    item.put("trace_url", traceId == null ? null : resolved.traceUrl(String.valueOf(traceId)));
                }
            }
        }
        return body;
    }
}
