package com.argus.web;

import com.argus.bridge.LangfuseLinkService;
import com.argus.execution.LaunchExecutionService;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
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
    private final LangfuseLinkService links;

    public ExecutionController(LaunchExecutionService execution, LangfuseLinkService links) {
        this.execution = execution;
        this.links = links;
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
     * 执行详情。
     *
     * <p>顺带附上 Langfuse 深链：`langfuse.dataset_url` 指向本轮数据集，
     * 每条用例的 `trace_url` 指向它自己的 trace。链接取不到（Bridge 未配置/不可用）时
     * 整个块缺省，不影响详情本身——"看不了详情"不该让评测结果接口失败。
     */
    @GetMapping("/execution")
    public Map<String, Object> status(@PathVariable String launchId) {
        Map<String, Object> body = execution.status(launchId);
        LangfuseLinkService.Links resolved = links.links();
        if (resolved == null) {
            return body;
        }
        String datasetName = body.get("dataset_name") == null ? null : String.valueOf(body.get("dataset_name"));
        body.put("langfuse", resolved.block(datasetName));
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
