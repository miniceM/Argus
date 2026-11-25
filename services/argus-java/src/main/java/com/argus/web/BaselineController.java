package com.argus.web;

import com.argus.execution.BaselineService;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 基线绑定接口。
 *
 * <p>路径按 Agent 归档（`/agents/{id}/baselines`）：基线是"这个 Agent 在这个环境下的参照"，
 * 不是某个 Launch 的属性，所以不放在 Launch 下。环境用查询参数，因为同一 Agent 在
 * poc / production 可能各有一条基线。
 */
@RestController
@RequestMapping("/api/v1")
public class BaselineController {

    /** 设置基线。字段名与前端一致用 snake_case。 */
    public record SetBaselineRequest(
            @JsonProperty("environment") String environment,
            @JsonProperty("launch_id") String launchId) {
    }

    private final BaselineService baselines;

    public BaselineController(BaselineService baselines) {
        this.baselines = baselines;
    }

    @GetMapping("/agents/{agentId}/baselines")
    public Map<String, Object> get(
            @PathVariable String agentId, @RequestParam("environment") String environment) {
        return baselines.get(agentId, environment);
    }

    @PutMapping("/agents/{agentId}/baselines")
    public Map<String, Object> set(
            @PathVariable String agentId, @RequestBody SetBaselineRequest request) {
        return baselines.set(agentId, request.environment(), request.launchId());
    }

    @DeleteMapping("/agents/{agentId}/baselines")
    public Map<String, Object> clear(
            @PathVariable String agentId, @RequestParam("environment") String environment) {
        return baselines.clear(agentId, environment);
    }

    /** 列表页一次拿齐某环境下的所有基线，避免每行单独查询。 */
    @GetMapping("/baselines")
    public Map<String, Object> list(@RequestParam("environment") String environment) {
        return baselines.list(environment);
    }
}
