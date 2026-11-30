package com.argus.execution;

import com.argus.bridge.LangfuseBridgeClient;
import com.argus.bridge.model.LangfuseCredentials;
import com.argus.bridge.model.ScoreList;
import com.argus.bridge.model.ScoreRow;
import com.argus.credentials.LangfuseCredentialCodec;
import com.argus.evaluation.BuiltinExecutors;
import com.argus.evaluation.EvaluatorBinding;
import com.argus.evaluation.QualityJudge;
import com.argus.evaluation.QualityRule;
import com.argus.evaluation.TypedEvaluationResult;
import com.argus.launch.LaunchRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 评分与质量结论：执行完成之后，把"输出"变成"证据"。
 *
 * <p>三条纪律：
 * <ol>
 *   <li>只跑 Manifest 里冻结的指标，不读"当前默认选择"；</li>
 *   <li>item 级指标在条目成功时立刻评，run 级指标（如 pass rate）在收口时评；</li>
 *   <li>结论由 {@link QualityJudge} 按冻结策略判定，缺证据一律 UNKNOWN，不用 0 分代替。</li>
 * </ol>
 */
@Service
public class LaunchScoringService {

    private static final Logger log = LoggerFactory.getLogger(LaunchScoringService.class);
    private static final String RUN_SCOPE_ITEM = "__run__";

    private final BuiltinExecutors executors;
    private final QualityJudge judge;
    private final EvaluationRepository results;
    private final LaunchRepository launches;
    private final ExecutionRepository executions;
    private final LangfuseBridgeClient bridge;
    private final LangfuseCredentialCodec credentialCodec;
    private final ObjectMapper mapper;

    public LaunchScoringService(
            BuiltinExecutors executors,
            QualityJudge judge,
            EvaluationRepository results,
            LaunchRepository launches,
            ExecutionRepository executions,
            LangfuseBridgeClient bridge,
            LangfuseCredentialCodec credentialCodec,
            ObjectMapper mapper) {
        this.executors = executors;
        this.judge = judge;
        this.results = results;
        this.launches = launches;
        this.executions = executions;
        this.bridge = bridge;
        this.credentialCodec = credentialCodec;
        this.mapper = mapper;
    }

    /**
     * 只重评不重调：用已落库的 `output_json` 重跑指标，**绝不调用 Agent**。
     *
     * <p>调用方必须先清空旧评分（`evaluation_results` 有唯一约束）。这里只处理
     * succeeded 且有输出的条目——失败/取消条目没有输出，重评它们等于编造证据。
     * 重评完仍然走 {@link #finalizeLaunch}，保证 run 级指标与结论跟条目级同源。
     *
     * @return 实际重评的条目数
     */
    public int reevaluate(String launchId, Map<String, Object> manifest) {
        int evaluated = 0;
        for (ExecutionRepository.ItemRow item : executions.itemsOf(launchId)) {
            if (!"succeeded".equals(item.status()) || item.outputJson() == null) {
                continue;
            }
            try {
                scoreItem(launchId, item.datasetItemId(), mapper.readTree(item.outputJson()), manifest);
                evaluated++;
            } catch (Exception e) {
                // 单条输出不可解析不能拖垮整轮重评：其余条目照常评，缺证据由判定层处理。
                log.warn("重评条目 {}/{} 失败: {}", launchId, item.datasetItemId(), e.getMessage());
            }
        }
        finalizeLaunch(launchId, manifest);
        return evaluated;
    }

    /** 条目成功后的 item 级评分。 */
    public void scoreItem(String launchId, String datasetItemId, JsonNode output, Map<String, Object> manifest) {
        JsonNode expected = expectedOutput(manifest, datasetItemId);
        for (Map<String, Object> binding : bindings(manifest)) {
            if (!"item".equals(String.valueOf(binding.get("scope")))) {
                continue;
            }
            // 托管评分不本地执行：它由 Langfuse 的 Rule 产出，收口时从 Score 读回（见 adoptManagedScores）。
            if (EvaluatorBinding.EXECUTOR_MANAGED.equals(String.valueOf(binding.get("executor_type")))) {
                continue;
            }
            String evaluatorId = String.valueOf(binding.get("id"));
            try {
                TypedEvaluationResult result = executors.execute(evaluatorId, output, expected, null);
                results.insert(launchId, datasetItemId, evaluatorId, stringOf(binding.get("binding_id")), result);
            } catch (Exception e) {
                // 单个指标失败不能假装成功，也不能拖垮其他指标：记录后由判定层当作"缺证据"。
                log.warn("指标 {} 在 {}/{} 上执行失败: {}", evaluatorId, launchId, datasetItemId, e.getMessage());
            }
        }
    }

    /** 收口：托管评分采纳 + run 级指标 + 逐条判定 + Launch 结论。 */
    public void finalizeLaunch(String launchId, Map<String, Object> manifest) {
        adoptManagedScores(launchId, manifest);
        scoreRunScope(launchId, manifest);

        List<QualityRule> rules = rules(manifest);
        Map<String, List<EvaluationRepository.ResultRow>> grouped = results.byItem(launchId);
        List<QualityJudge.ItemDecision> decisions = new ArrayList<>();
        for (Map.Entry<String, List<EvaluationRepository.ResultRow>> entry : grouped.entrySet()) {
            if (RUN_SCOPE_ITEM.equals(entry.getKey())) {
                continue;
            }
            Map<String, TypedEvaluationResult> byEvaluator = new LinkedHashMap<>();
            for (EvaluationRepository.ResultRow row : entry.getValue()) {
                byEvaluator.put(row.evaluatorId(), row.toTyped());
            }
            decisions.add(judge.decideItem(entry.getKey(), rules, byEvaluator));
        }

        QualityJudge.LaunchDecision decision = judge.decideLaunch(decisions);
        launches.updateQuality(launchId, decision.conclusion(), writeJson(decision.toPayload()));
        log.info(
                "Launch {} 质量结论 {}（未知原因 {} 条，违反 {} 条）",
                launchId,
                decision.conclusion(),
                decision.unknownReasons().size(),
                decision.violations().size());
    }

    /**
     * run 级指标：把已存的 item 结果组装成 `item_results`，再交给执行器。
     * 只读库里的结果，不重新调用 Agent。
     */
    private void scoreRunScope(String launchId, Map<String, Object> manifest) {
        List<Map<String, Object>> itemResults = new ArrayList<>();
        results.byItem(launchId).forEach((itemId, rows) -> {
            if (RUN_SCOPE_ITEM.equals(itemId)) {
                return;
            }
            List<Map<String, Object>> evaluations = new ArrayList<>();
            for (EvaluationRepository.ResultRow row : rows) {
                Map<String, Object> score = new LinkedHashMap<>();
                score.put("name", row.evaluatorId());
                score.put("value", row.numericValue() != null ? row.numericValue() : row.booleanValue());
                evaluations.add(score);
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("dataset_item_id", itemId);
            item.put("evaluations", evaluations);
            itemResults.add(item);
        });

        JsonNode itemResultsNode = mapper.valueToTree(itemResults);
        for (Map<String, Object> binding : bindings(manifest)) {
            if (!"run".equals(String.valueOf(binding.get("scope")))) {
                continue;
            }
            String evaluatorId = String.valueOf(binding.get("id"));
            try {
                TypedEvaluationResult result = executors.execute(evaluatorId, null, null, itemResultsNode);
                results.insert(launchId, RUN_SCOPE_ITEM, evaluatorId, stringOf(binding.get("binding_id")), result);
            } catch (Exception e) {
                log.warn("run 级指标 {} 在 {} 上执行失败: {}", evaluatorId, launchId, e.getMessage());
            }
        }
    }

    /**
     * 采纳 Langfuse 托管评分（EVAL）。
     *
     * <p>只读不执行：按条目 `trace_id` 查该 trace 上的 EVAL Score，校验 `rule_id` 后落库。
     * 找不到 / 校验不过 / 类型不符 → **不写**（判定层按缺证据处理），绝不硬造 0。
     * Bridge 不可用时只记日志，不影响已完成的执行与内置评分。
     */
    private void adoptManagedScores(String launchId, Map<String, Object> manifest) {
        List<Map<String, Object>> managed = new ArrayList<>();
        for (Map<String, Object> binding : bindings(manifest)) {
            if (EvaluatorBinding.EXECUTOR_MANAGED.equals(String.valueOf(binding.get("executor_type")))) {
                managed.add(binding);
            }
        }
        if (managed.isEmpty()) {
            return;
        }
        // 托管评分从 Langfuse 读，必须用本轮绑定的凭据；没有绑定就不采纳（缺证据）。
        LaunchRepository.LaunchRow launch = launches.findById(launchId).orElse(null);
        if (launch == null) {
            return;
        }
        LangfuseCredentials credentials = credentialCodec.open(
                launch.langfuseCiphertext(), launch.langfuseNonce());
        if (credentials == null) {
            return;
        }
        for (ExecutionRepository.ItemRow item : executions.itemsOf(launchId)) {
            if (!"succeeded".equals(item.status()) || item.traceId() == null || item.traceId().isBlank()) {
                continue;
            }
            for (Map<String, Object> binding : managed) {
                adoptOne(launchId, item, binding, credentials);
            }
        }
    }

    private void adoptOne(
            String launchId,
            ExecutionRepository.ItemRow item,
            Map<String, Object> binding,
            LangfuseCredentials credentials) {
        String evaluatorId = String.valueOf(binding.get("id"));
        Map<String, Object> params = asMap(binding.get("params"));
        String scoreName = params.get("score_name") == null
                ? evaluatorId
                : String.valueOf(params.get("score_name"));
        String ruleId = params.get("rule_id") == null ? null : String.valueOf(params.get("rule_id"));
        try {
            ScoreList scores = bridge.scores(item.traceId(), null, scoreName, "EVAL", 50, credentials);
            List<ScoreRow> rows = scores == null || scores.scores() == null ? List.of() : scores.scores();
            ScoreRow match = null;
            for (ScoreRow row : rows) {
                // rule_id 是防串依据：同名但来自别的 Rule 的分数不能采纳。
                if (ruleId == null || ruleId.equals(row.evaluationRuleId())) {
                    match = row;
                    break;
                }
            }
            if (match == null) {
                return;
            }
            TypedEvaluationResult result = toTyped(
                    evaluatorId, stringOf(binding.get("result_type")), match.value(), match.comment());
            if (result == null) {
                log.warn(
                        "托管评分 {} 的类型 {} 与值 {} 不匹配，未采纳",
                        evaluatorId, binding.get("result_type"), match.value());
                return;
            }
            results.insert(launchId, item.datasetItemId(), evaluatorId, stringOf(binding.get("binding_id")), result);
        } catch (Exception e) {
            log.warn("采纳托管评分失败 {}/{}: {}", launchId, evaluatorId, e.getMessage());
        }
    }

    /** 类型不符返回 null：宁可缺证据，也不把字符串/异常值硬转成数字。 */
    private static TypedEvaluationResult toTyped(String id, String resultType, Object value, String comment) {
        String type = resultType == null ? "" : resultType.toLowerCase(Locale.ROOT);
        if ("numeric".equals(type) && value instanceof Number number) {
            return TypedEvaluationResult.numeric(id, number.doubleValue(), comment);
        }
        if ("boolean".equals(type)) {
            if (value instanceof Boolean flag) {
                return TypedEvaluationResult.bool(id, flag, comment);
            }
            if (value instanceof Number number) {
                return TypedEvaluationResult.bool(id, number.doubleValue() != 0, comment);
            }
        }
        if ("categorical".equals(type) && value != null) {
            return TypedEvaluationResult.categorical(id, String.valueOf(value), comment);
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    // ---- Manifest 读取 ----

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> bindings(Map<String, Object> manifest) {
        Object raw = manifest.get("evaluators");
        return raw instanceof List ? (List<Map<String, Object>>) raw : List.of();
    }

    @SuppressWarnings("unchecked")
    private List<QualityRule> rules(Map<String, Object> manifest) {
        Object policy = manifest.get("quality_policy");
        if (!(policy instanceof Map<?, ?> policyMap)) {
            return List.of();
        }
        Object raw = policyMap.get("rules");
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<QualityRule> rules = new ArrayList<>();
        for (Object entry : list) {
            rules.add(QualityRule.fromMap((Map<String, Object>) entry));
        }
        return rules;
    }

    @SuppressWarnings("unchecked")
    private JsonNode expectedOutput(Map<String, Object> manifest, String datasetItemId) {
        Object dataset = manifest.get("dataset");
        if (!(dataset instanceof Map<?, ?> datasetMap)) {
            return mapper.createObjectNode();
        }
        Object items = datasetMap.get("items");
        if (!(items instanceof List<?> list)) {
            return mapper.createObjectNode();
        }
        for (Object raw : list) {
            Map<String, Object> row = (Map<String, Object>) raw;
            if (datasetItemId.equals(String.valueOf(row.get("id")))) {
                return mapper.valueToTree(row.get("expected_output"));
            }
        }
        return mapper.createObjectNode();
    }

    private String writeJson(Object payload) {
        try {
            return mapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException("质量判定序列化失败", e);
        }
    }

    private static String stringOf(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
