package com.argus.web;

import com.argus.registry.RegistryService;
import com.argus.registry.model.AgentVersionView;
import com.argus.registry.model.AgentView;
import com.argus.registry.model.CreateAgentRequest;
import com.argus.registry.model.CreateAgentVersionRequest;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Agent 与版本注册。业务边界：只做登记与冻结声明，不触发 Langfuse 调用。 */
@RestController
@RequestMapping("/api/v1")
public class RegistryController {

    private final RegistryService registry;

    public RegistryController(RegistryService registry) {
        this.registry = registry;
    }

    @PostMapping("/agents")
    @ResponseStatus(HttpStatus.CREATED)
    public AgentView createAgent(@RequestBody CreateAgentRequest request) {
        return registry.createAgent(request);
    }

    @GetMapping("/agents")
    public Map<String, Object> listAgents() {
        List<AgentView> agents = registry.listAgents();
        return Map.of("count", agents.size(), "agents", agents);
    }

    @GetMapping("/agents/{agentId}")
    public AgentView getAgent(@PathVariable String agentId) {
        return registry.getAgent(agentId);
    }

    @PostMapping("/agents/{agentId}/versions")
    @ResponseStatus(HttpStatus.CREATED)
    public AgentVersionView createVersion(
            @PathVariable String agentId, @RequestBody CreateAgentVersionRequest request) {
        return registry.createVersion(agentId, request);
    }

    @GetMapping("/agents/{agentId}/versions")
    public Map<String, Object> listVersions(@PathVariable String agentId) {
        List<AgentVersionView> versions = registry.listVersions(agentId);
        return Map.of("count", versions.size(), "versions", versions);
    }

    @GetMapping("/agent-versions/{versionId}")
    public AgentVersionView getVersion(@PathVariable String versionId) {
        return registry.getVersion(versionId);
    }
}
