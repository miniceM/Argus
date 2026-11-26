package com.argus.web;

import com.argus.execution.ReleaseGateService;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 发布门禁。
 *
 * <p>判定是"记录 + 结论"，不是"阻止某个动作"：Argus 不管发布系统，
 * 只负责给出可审计的放行/拦截结论与理由。调用方据 decision 决定是否发布。
 */
@RestController
@RequestMapping("/api/v1/release-gates")
public class ReleaseGateController {

    private final ReleaseGateService gates;

    public ReleaseGateController(ReleaseGateService gates) {
        this.gates = gates;
    }

    /** 对某一轮做门禁判定；基线不传时用该 Agent+环境的固化基线。 */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> evaluate(@RequestBody ReleaseGateService.Request request) {
        return gates.evaluate(request);
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable String id) {
        return gates.get(id);
    }

    @GetMapping
    public Map<String, Object> list(
            @RequestParam(name = "agent_id", required = false) String agentId,
            @RequestParam(name = "environment", required = false) String environment,
            @RequestParam(name = "limit", defaultValue = "50") int limit) {
        return gates.list(agentId, environment, limit);
    }
}
