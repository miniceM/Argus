package com.argus.web;

import com.argus.bridge.LangfuseBridgeClient;
import com.argus.bridge.model.BridgeHealth;
import com.argus.bridge.model.CandidateList;
import com.argus.bridge.model.ConnectionView;
import com.argus.bridge.model.DatasetSnapshot;
import com.argus.bridge.model.LangfuseCredentials;
import com.argus.bridge.model.ObservationList;
import com.argus.bridge.model.ScoreList;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 桥接连通性验证面 + 只读查询转发。
 *
 * <p>凭据来源：入站请求头（X-Langfuse-*）。Java 侧负责持有与解密，
 * 按请求转发给 Bridge；Bridge 不持久化。三个头都不提供时，Bridge 使用自身环境配置。
 */
@RestController
@RequestMapping("/api/v1/bridge")
public class BridgeController {

    private final LangfuseBridgeClient client;

    public BridgeController(LangfuseBridgeClient client) {
        this.client = client;
    }

    @GetMapping("/health")
    public Map<String, String> health() {
        return Map.of("status", "ok", "module", "argus-java");
    }

    @GetMapping("/health/upstream")
    public BridgeHealth upstreamHealth() {
        return client.upstreamHealth();
    }

    @GetMapping("/connection")
    public ConnectionView connection(
            @RequestHeader(name = "X-Langfuse-Base-Url", required = false) String baseUrl,
            @RequestHeader(name = "X-Langfuse-Public-Key", required = false) String publicKey,
            @RequestHeader(name = "X-Langfuse-Secret-Key", required = false) String secretKey,
            @RequestHeader(name = "X-Langfuse-Project-Id", required = false) String projectId) {
        return client.connection(credentials(baseUrl, publicKey, secretKey, projectId));
    }

    @GetMapping("/datasets/{name}")
    public DatasetSnapshot dataset(
            @PathVariable String name,
            @RequestParam(name = "version", required = false) String version,
            @RequestHeader(name = "X-Langfuse-Base-Url", required = false) String baseUrl,
            @RequestHeader(name = "X-Langfuse-Public-Key", required = false) String publicKey,
            @RequestHeader(name = "X-Langfuse-Secret-Key", required = false) String secretKey,
            @RequestHeader(name = "X-Langfuse-Project-Id", required = false) String projectId) {
        return client.dataset(name, version, credentials(baseUrl, publicKey, secretKey, projectId));
    }

    @GetMapping("/scores")
    public ScoreList scores(
            @RequestParam(name = "trace_id") String traceId,
            @RequestParam(name = "observation_id", required = false) String observationId,
            @RequestParam(name = "name", required = false) String name,
            @RequestParam(name = "source", required = false) String source,
            @RequestParam(name = "limit", required = false) Integer limit,
            @RequestHeader(name = "X-Langfuse-Base-Url", required = false) String baseUrl,
            @RequestHeader(name = "X-Langfuse-Public-Key", required = false) String publicKey,
            @RequestHeader(name = "X-Langfuse-Secret-Key", required = false) String secretKey,
            @RequestHeader(name = "X-Langfuse-Project-Id", required = false) String projectId) {
        return client.scores(
                traceId, observationId, name, source, limit, credentials(baseUrl, publicKey, secretKey, projectId));
    }

    @GetMapping("/candidates")
    public CandidateList candidates(
            @RequestParam(name = "environment") String environment,
            @RequestHeader(name = "X-Langfuse-Base-Url", required = false) String baseUrl,
            @RequestHeader(name = "X-Langfuse-Public-Key", required = false) String publicKey,
            @RequestHeader(name = "X-Langfuse-Secret-Key", required = false) String secretKey,
            @RequestHeader(name = "X-Langfuse-Project-Id", required = false) String projectId) {
        return client.candidates(environment, credentials(baseUrl, publicKey, secretKey, projectId));
    }

    @GetMapping("/observations")
    public ObservationList observations(
            @RequestParam(name = "trace_id") String traceId,
            @RequestParam(name = "limit", required = false) Integer limit,
            @RequestHeader(name = "X-Langfuse-Base-Url", required = false) String baseUrl,
            @RequestHeader(name = "X-Langfuse-Public-Key", required = false) String publicKey,
            @RequestHeader(name = "X-Langfuse-Secret-Key", required = false) String secretKey,
            @RequestHeader(name = "X-Langfuse-Project-Id", required = false) String projectId) {
        return client.observations(traceId, limit, credentials(baseUrl, publicKey, secretKey, projectId));
    }

    private LangfuseCredentials credentials(String baseUrl, String publicKey, String secretKey, String projectId) {
        return ForwardedCredentials.from(baseUrl, publicKey, secretKey, projectId).credentials();
    }
}
