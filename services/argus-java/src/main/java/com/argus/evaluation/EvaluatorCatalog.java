package com.argus.evaluation;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/**
 * 内置 Evaluator 目录（冻结语义）。
 *
 * <p>数据来自 `evaluator-catalog.json`，该文件由 Python 侧真实模块导出。
 * 加载时会**重算每个定义的 content_digest**：不一致直接启动失败——宁可起不来，
 * 也不能带着漂移的测量语义去冻结 Launch。
 */
@Component
public class EvaluatorCatalog {

    private static final String RESOURCE = "evaluator-catalog.json";

    private final Map<String, Map<String, EvaluatorDefinition>> byIdAndVersion = new LinkedHashMap<>();
    private final Map<String, EvaluatorDefinition> defaults = new LinkedHashMap<>();
    private final String catalogSource;

    public EvaluatorCatalog(ObjectMapper mapper) {
        Map<String, Object> root;
        try (InputStream in = new ClassPathResource(RESOURCE).getInputStream()) {
            root = mapper.readValue(in, new TypeReference<LinkedHashMap<String, Object>>() {
            });
        } catch (IOException e) {
            throw new IllegalStateException("无法读取 " + RESOURCE, e);
        }
        this.catalogSource = String.valueOf(root.getOrDefault("source", "unknown"));
        List<?> entries = (List<?>) root.get("evaluators");
        if (entries == null || entries.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " 中没有 evaluator 定义");
        }
        for (Object raw : entries) {
            EvaluatorDefinition definition = toDefinition(mapper, asMap(raw));
            String computed = definition.computeContentDigest();
            if (!computed.equals(definition.contentDigest())) {
                throw new IllegalStateException(
                        "Evaluator '%s@%s' 的 measurement digest 与目录不一致：目录值 %s，重算值 %s"
                                .formatted(
                                        definition.id(),
                                        definition.version(),
                                        definition.contentDigest(),
                                        computed));
            }
            // 目录声明"内置可执行"，Java 就必须真有实现：否则冻结进 Manifest 的
            // contract_status / release_eligible 会变成一句谎话。
            if ("builtin_python".equals(definition.executorType())
                    && !BuiltinExecutors.supports(definition.id())) {
                throw new IllegalStateException(
                        "Evaluator '%s@%s' 声明 executor_type=builtin_python，但 Java 执行器未实现"
                                .formatted(definition.id(), definition.version()));
            }
            byIdAndVersion
                    .computeIfAbsent(definition.id(), key -> new LinkedHashMap<>())
                    .put(definition.version(), definition);
            defaults.putIfAbsent(definition.id(), definition);
        }
    }

    public Optional<EvaluatorDefinition> find(String id, String version) {
        Map<String, EvaluatorDefinition> versions = byIdAndVersion.get(id);
        if (versions == null) {
            return Optional.empty();
        }
        if (version == null || version.isBlank()) {
            return Optional.ofNullable(defaults.get(id));
        }
        return Optional.ofNullable(versions.get(version));
    }

    public EvaluatorDefinition require(String id, String version) {
        return find(id, version)
                .orElseThrow(() -> new IllegalArgumentException("未知的评测指标: " + id + "@" + version));
    }

    public List<EvaluatorDefinition> all() {
        return List.copyOf(defaults.values());
    }

    public List<EvaluatorDefinition> defaultSelected() {
        return defaults.values().stream().filter(EvaluatorDefinition::defaultSelected).toList();
    }

    public String source() {
        return catalogSource;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    private static EvaluatorDefinition toDefinition(ObjectMapper mapper, Map<String, Object> row) {
        return new EvaluatorDefinition(
                str(row, "id"),
                str(row, "name"),
                str(row, "display_description"),
                bool(row, "default_selected"),
                str(row, "version"),
                str(row, "result_type"),
                str(row, "scope"),
                dbl(row, "threshold"),
                str(row, "direction"),
                bool(row, "critical"),
                str(row, "implementation_ref"),
                str(row, "executor_type"),
                map(row, "input_contract"),
                map(row, "output_contract"),
                map(row, "param_schema"),
                list(row, "category_values"),
                list(row, "ordered_category_values"),
                map(row, "measurement_payload"),
                str(row, "content_digest"));
    }

    private static String str(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value == null ? null : String.valueOf(value);
    }

    private static boolean bool(Map<String, Object> row, String key) {
        return Boolean.TRUE.equals(row.get(key));
    }

    private static double dbl(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value instanceof Number number ? number.doubleValue() : 0.0;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value instanceof Map ? (Map<String, Object>) value : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<String> list(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value instanceof List ? (List<String>) value : null;
    }
}
