package com.argus.web;

import com.argus.bridge.LangfuseBridgeClient;
import com.argus.bridge.model.CandidateList;
import com.argus.bridge.model.ConnectionView;
import com.argus.bridge.model.DatasetSnapshot;
import com.argus.bridge.model.ObservationList;
import com.argus.bridge.model.ScoreList;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 桥接连通性的最小验证面。
 *
 * <p>这些端点只用于确认 Java → Python → Langfuse 这条链路可用，
 * 不承载评测业务语义；业务端点将在后续迭代中按领域逐步加入。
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

    @GetMapping("/connection")
    public ConnectionView connection() {
        return client.connection();
    }

    @GetMapping("/datasets/{name}")
    public DatasetSnapshot dataset(
            @PathVariable String name,
            @RequestParam(name = "version", required = false) String version) {
        return client.dataset(name, version);
    }

    @GetMapping("/scores")
    public ScoreList scores(
            @RequestParam(name = "trace_id") String traceId,
            @RequestParam(name = "observation_id", required = false) String observationId,
            @RequestParam(name = "name", required = false) String name,
            @RequestParam(name = "source", required = false) String source,
            @RequestParam(name = "limit", required = false) Integer limit) {
        return client.scores(traceId, observationId, name, source, limit);
    }

    @GetMapping("/candidates")
    public CandidateList candidates(@RequestParam(name = "environment") String environment) {
        return client.candidates(environment);
    }

    @GetMapping("/observations")
    public ObservationList observations(
            @RequestParam(name = "trace_id") String traceId,
            @RequestParam(name = "limit", required = false) Integer limit) {
        return client.observations(traceId, limit);
    }
}
