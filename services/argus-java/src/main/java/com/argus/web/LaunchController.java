package com.argus.web;

import com.argus.bridge.model.LangfuseCredentials;
import com.argus.evaluation.EvaluatorCatalog;
import com.argus.evaluation.EvaluatorDefinition;
import com.argus.launch.LaunchService;
import com.argus.launch.model.CreateLaunchRequest;
import com.argus.launch.model.LaunchView;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 评测任务的冻结与查询。
 *
 * <p>创建时的 Langfuse 凭据与只读接口一致：可选 `X-Langfuse-*` 头；
 * 三项都缺时由 A 用自身环境配置访问。载荷里绝不回显密钥。
 */
@RestController
@RequestMapping("/api/v1")
public class LaunchController {

    private final LaunchService launches;
    private final EvaluatorCatalog catalog;

    public LaunchController(LaunchService launches, EvaluatorCatalog catalog) {
        this.launches = launches;
        this.catalog = catalog;
    }

    @PostMapping("/experiment-launches")
    @ResponseStatus(HttpStatus.CREATED)
    public LaunchView create(
            @RequestBody CreateLaunchRequest request,
            @RequestHeader(name = "X-Langfuse-Base-Url", required = false) String baseUrl,
            @RequestHeader(name = "X-Langfuse-Public-Key", required = false) String publicKey,
            @RequestHeader(name = "X-Langfuse-Secret-Key", required = false) String secretKey,
            @RequestHeader(name = "X-Langfuse-Project-Id", required = false) String projectId) {
        LangfuseCredentials credentials =
                ForwardedCredentials.from(baseUrl, publicKey, secretKey, projectId).credentials();
        return launches.create(request, credentials);
    }

    @GetMapping("/experiment-launches")
    public Map<String, Object> list() {
        List<LaunchView> items = launches.list();
        return Map.of("count", items.size(), "launches", items);
    }

    @GetMapping("/experiment-launches/{id}")
    public LaunchView get(@PathVariable String id) {
        return launches.get(id);
    }

    /** 可用评测指标（冻结目录）。只读，便于控制台选择与排障。 */
    @GetMapping("/evaluators")
    public Map<String, Object> evaluators() {
        List<Map<String, Object>> items = catalog.all().stream()
                .map(LaunchController::summarize)
                .toList();
        return Map.of("count", items.size(), "catalog_source", catalog.source(), "evaluators", items);
    }

    private static Map<String, Object> summarize(EvaluatorDefinition definition) {
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("id", definition.id());
        row.put("name", definition.name());
        row.put("version", definition.version());
        row.put("result_type", definition.resultType());
        row.put("scope", definition.scope());
        row.put("threshold", definition.threshold());
        row.put("direction", definition.direction());
        row.put("critical", definition.critical());
        row.put("default_selected", definition.defaultSelected());
        row.put("definition_digest", definition.definitionDigest());
        row.put("description", definition.displayDescription() == null ? "" : definition.displayDescription());
        return row;
    }
}
