package com.argus.web;

import com.argus.bridge.model.LangfuseCredentials;
import com.argus.registry.RegistryService;
import com.argus.registry.model.AgentVersionView;
import com.argus.registry.model.AgentView;
import com.argus.registry.model.CreateAgentRequest;
import com.argus.registry.model.CreateAgentVersionRequest;
import com.argus.registry.model.LangfuseBindingRequest;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Agent 与版本注册。
 *
 * <p>Langfuse 绑定发生在 Agent 上：注册时可一并绑定（body `langfuse` 或 `X-Langfuse-*` 头），
 * 之后用 `PUT /agents/{id}/langfuse` 换绑。评测每轮复用这条绑定，不必重复传凭据。
 *
 * <p>业务边界：只做登记与冻结声明，绑定时不访问 Langfuse（是否可用在发起评测时才验证）。
 */
@RestController
@RequestMapping("/api/v1")
public class RegistryController {

    private final RegistryService registry;

    public RegistryController(RegistryService registry) {
        this.registry = registry;
    }

    @PostMapping("/agents")
    @ResponseStatus(HttpStatus.CREATED)
    public AgentView createAgent(
            @RequestBody CreateAgentRequest request,
            @RequestHeader(name = "X-Langfuse-Base-Url", required = false) String baseUrl,
            @RequestHeader(name = "X-Langfuse-Public-Key", required = false) String publicKey,
            @RequestHeader(name = "X-Langfuse-Secret-Key", required = false) String secretKey,
            @RequestHeader(name = "X-Langfuse-Project-Id", required = false) String projectId) {
        LangfuseCredentials credentials = request.langfuse() != null
                ? fromBody(request.langfuse())
                : ForwardedCredentials.from(baseUrl, publicKey, secretKey, projectId).credentials();
        return registry.createAgent(request, credentials);
    }

    /** 绑定或换绑：只影响之后新发起的评测，历史轮次保留各自冻结的凭据快照。 */
    @PutMapping("/agents/{agentId}/langfuse")
    public AgentView bindLangfuse(
            @PathVariable String agentId,
            @RequestBody(required = false) LangfuseBindingRequest body,
            @RequestHeader(name = "X-Langfuse-Base-Url", required = false) String baseUrl,
            @RequestHeader(name = "X-Langfuse-Public-Key", required = false) String publicKey,
            @RequestHeader(name = "X-Langfuse-Secret-Key", required = false) String secretKey,
            @RequestHeader(name = "X-Langfuse-Project-Id", required = false) String projectId) {
        LangfuseCredentials credentials = body != null
                ? fromBody(body)
                : ForwardedCredentials.from(baseUrl, publicKey, secretKey, projectId).credentials();
        return registry.bindLangfuse(agentId, credentials);
    }

    @DeleteMapping("/agents/{agentId}/langfuse")
    public AgentView unbindLangfuse(@PathVariable String agentId) {
        return registry.unbindLangfuse(agentId);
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

    /** body 形式与 header 形式同一套校验：三项齐全，project_id 可选。 */
    private static LangfuseCredentials fromBody(LangfuseBindingRequest body) {
        return ForwardedCredentials.from(
                        body.baseUrl(), body.publicKey(), body.secretKey(), body.projectId())
                .credentials();
    }
}
