package com.argus.web;

import com.argus.execution.LaunchExecutionService;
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

    public ExecutionController(LaunchExecutionService execution) {
        this.execution = execution;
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

    @GetMapping("/execution")
    public Map<String, Object> status(@PathVariable String launchId) {
        return execution.status(launchId);
    }
}
