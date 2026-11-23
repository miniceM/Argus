package com.argus.web;

import com.argus.evaluation.BuiltinExecutors;
import com.argus.evaluation.EvaluatorCatalog;
import com.argus.evaluation.EvaluatorDefinition;
import com.argus.evaluation.TypedEvaluationResult;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 指标目录与本地试算。
 *
 * <p>`preview` 只用于验证执行器语义：拿一段真实响应跑一遍，看结果类型和说明是否符合预期。
 * 它**不产生证据**——真正的评分发生在执行管线里，且结果要落库、要能追溯。
 */
@RestController
@RequestMapping("/api/v1")
public class EvaluatorController {

    private final EvaluatorCatalog catalog;
    private final BuiltinExecutors executors;

    public EvaluatorController(EvaluatorCatalog catalog, BuiltinExecutors executors) {
        this.catalog = catalog;
        this.executors = executors;
    }

    @GetMapping("/evaluators")
    public Map<String, Object> evaluators() {
        List<Map<String, Object>> items = catalog.all().stream().map(EvaluatorController::summarize).toList();
        return Map.of("count", items.size(), "catalog_source", catalog.source(), "evaluators", items);
    }

    @PostMapping("/evaluators/{evaluatorId}/preview")
    public Map<String, Object> preview(
            @PathVariable String evaluatorId, @RequestBody PreviewRequest request) {
        TypedEvaluationResult result =
                executors.execute(evaluatorId, request.output(), request.expectedOutput(), null);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("evaluator_id", result.evaluatorId());
        body.put("value", result.value());
        body.put("data_type", result.dataType());
        body.put("comment", result.comment());
        return body;
    }

    public record PreviewRequest(
            @JsonProperty("output") JsonNode output,
            @JsonProperty("expected_output") JsonNode expectedOutput) {
    }

    private static Map<String, Object> summarize(EvaluatorDefinition definition) {
        Map<String, Object> row = new LinkedHashMap<>();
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
