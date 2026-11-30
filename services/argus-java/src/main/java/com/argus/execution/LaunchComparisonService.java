package com.argus.execution;

import com.argus.bridge.LangfuseLinkService;
import com.argus.common.ApiException;
import com.argus.launch.LaunchRepository;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.stereotype.Service;

/**
 * 同一 Agent 多次评测的横向对比。
 *
 * <p>设计取舍：
 * <ul>
 *   <li><b>先判可比性，再比数值</b>：数据集快照、环境、指标集合不同时直接拒绝，
 *       而不是把不可比的数字并排展示——那种"对比"只会误导决策。</li>
 *   <li><b>结论以基线为准</b>：默认第一个 Launch 为基线，也可以显式指定；
 *       每个条目相对基线给出 regressed / improved / same / unknown。</li>
 *   <li><b>结论复用评测结论</b>：条目结论来自 {@link LaunchExecutionService#status} 的
 *       重算结果（评分 + 冻结策略），不在这里另写一套判定。</li>
 * </ul>
 *
 * <p>当前只支持 2–5 个 Launch：更多时页面读不动，也超出"同一 Agent 横评"的实际用法。
 */
@Service
public class LaunchComparisonService {

    private static final int MIN_LAUNCHES = 2;
    private static final int MAX_LAUNCHES = 5;

    private final LaunchRepository launches;
    private final LaunchExecutionService execution;
    private final BaselineService baselines;
    private final LangfuseLinkService links;
    private final ObjectMapper mapper;

    public LaunchComparisonService(
            LaunchRepository launches,
            LaunchExecutionService execution,
            BaselineService baselines,
            LangfuseLinkService links,
            ObjectMapper mapper) {
        this.launches = launches;
        this.execution = execution;
        this.baselines = baselines;
        this.links = links;
        this.mapper = mapper;
    }

    /** 一次对比的输入：Launch 列表（保序）与可选基线。字段名与前端/文档一致用 snake_case。 */
    public record Request(
            @JsonProperty("launch_ids") List<String> launchIds,
            @JsonProperty("baseline_launch_id") String baselineLaunchId) {
    }

    public Map<String, Object> compare(Request request) {
        List<String> ids = request == null ? null : request.launchIds();
        if (ids == null || ids.size() < MIN_LAUNCHES) {
            throw ApiException.badRequest("COMPARISON_TOO_FEW", "至少选择 2 个评测任务");
        }
        if (ids.size() > MAX_LAUNCHES) {
            throw ApiException.badRequest("COMPARISON_TOO_MANY", "最多选择 " + MAX_LAUNCHES + " 个评测任务");
        }
        List<String> distinct = new ArrayList<>(new LinkedHashSet<>(ids));
        if (distinct.size() != ids.size()) {
            throw ApiException.badRequest("COMPARISON_DUPLICATE", "同一评测任务不能重复选择");
        }

        List<LaunchRepository.LaunchRow> rows = new ArrayList<>();
        for (String id : distinct) {
            rows.add(launches.findById(id).orElseThrow(
                    () -> ApiException.notFound("LAUNCH_NOT_FOUND", "Launch 不存在: " + id)));
        }

        // 基线解析优先级：显式传参 > 该 Agent+环境的固化基线 > 第一个选中项。
        // 固化基线若未被勾选，会在可比的前提下自动补进来——否则"设了基线还要记得勾"
        // 就是另一种口径漂移。
        String explicit = request.baselineLaunchId() == null || request.baselineLaunchId().isBlank()
                ? null
                : request.baselineLaunchId();
        String stored = baselines.baselineLaunchId(rows.get(0).agentId(), rows.get(0).environment());
        String baselineId;
        String baselineSource;
        String note = null;

        if (explicit != null) {
            if (!distinct.contains(explicit)) {
                throw ApiException.badRequest("COMPARISON_BASELINE_NOT_SELECTED", "基线必须是已选任务之一");
            }
            baselineId = explicit;
            baselineSource = "explicit";
        } else if (stored != null && distinct.contains(stored)) {
            baselineId = stored;
            baselineSource = "stored";
        } else if (stored != null) {
            LaunchRepository.LaunchRow storedRow = launches.findById(stored).orElse(null);
            if (storedRow == null) {
                baselineId = rows.get(0).id();
                baselineSource = "selection";
                note = "固化基线指向的任务已不存在，已改用第一个选中项";
            } else if (!comparabilityReasons(List.of(rows.get(0), storedRow)).isEmpty()) {
                baselineId = rows.get(0).id();
                baselineSource = "selection";
                note = "固化基线与本次选择的数据集/环境/指标不同，未自动加入；如需用它请单独选中";
            } else if (rows.size() >= MAX_LAUNCHES) {
                throw ApiException.badRequest(
                        "COMPARISON_BASELINE_CAPACITY",
                        "固化基线未在选中列表里，而当前已选 " + rows.size() + " 个（含基线最多 "
                                + MAX_LAUNCHES + " 个）；请减少一个或把基线一起选上");
            } else {
                rows.add(0, storedRow);
                baselineId = stored;
                baselineSource = "stored";
                note = "已自动加入固化基线";
            }
        } else {
            baselineId = rows.get(0).id();
            baselineSource = "selection";
        }

        List<String> reasons = comparabilityReasons(rows);
        if (!reasons.isEmpty()) {
            throw ApiException.conflict("COMPARISON_INCOMPARABLE", String.join("；", reasons));
        }

        return build(rows, baselineId, baselineSource, stored, note);
    }

    /**
     * 只做可比性检查，不抛异常、不组装对比结果。
     *
     * <p>供 ReleaseGate 复用：门禁要把"不可比"判成 BLOCKED 并留理由，
     * 而不是像横评接口那样直接 409（那会让"拦截"变成"接口报错"）。
     */
    public List<String> checkComparability(List<String> launchIds) {
        List<LaunchRepository.LaunchRow> rows = new ArrayList<>();
        for (String id : launchIds) {
            rows.add(launches.findById(id).orElseThrow(
                    () -> ApiException.notFound("LAUNCH_NOT_FOUND", "Launch 不存在: " + id)));
        }
        return comparabilityReasons(rows);
    }

    // ---- 可比性 ----

    private List<String> comparabilityReasons(List<LaunchRepository.LaunchRow> rows) {
        List<String> reasons = new ArrayList<>();
        LaunchRepository.LaunchRow first = rows.get(0);

        for (LaunchRepository.LaunchRow row : rows.subList(1, rows.size())) {
            if (!first.agentId().equals(row.agentId())) {
                reasons.add("不是同一个 Agent：" + first.agentId() + " vs " + row.agentId());
            }
            if (!first.datasetName().equals(row.datasetName())
                    || !first.snapshotDigest().equals(row.snapshotDigest())) {
                reasons.add("数据集快照不同（" + first.datasetName() + " vs " + row.datasetName()
                        + "），同一条用例已经不可比");
            }
            if (!first.environment().equals(row.environment())) {
                reasons.add("环境不同：" + first.environment() + " vs " + row.environment());
            }
        }

        Set<String> baselineRules = ruleIds(first);
        for (LaunchRepository.LaunchRow row : rows.subList(1, rows.size())) {
            if (!baselineRules.equals(ruleIds(row))) {
                reasons.add("评测指标集合不同：" + baselineRules + " vs " + ruleIds(row));
            }
        }
        return new ArrayList<>(new LinkedHashSet<>(reasons));
    }

    /** 参与判定的指标集合（取冻结策略里的规则，而不是评分表里出现过的 id）。 */
    private Set<String> ruleIds(LaunchRepository.LaunchRow row) {
        Set<String> ids = new TreeSet<>();
        Map<String, Object> manifest = readManifest(row.manifestJson());
        Object policy = manifest.get("quality_policy");
        if (policy instanceof Map<?, ?> map && map.get("rules") instanceof List<?> rules) {
            for (Object raw : rules) {
                if (raw instanceof Map<?, ?> rule && rule.get("evaluator_id") != null) {
                    ids.add(String.valueOf(rule.get("evaluator_id")));
                }
            }
        }
        return ids;
    }

    // ---- 组装结果 ----

    private Map<String, Object> build(
            List<LaunchRepository.LaunchRow> rows,
            String baselineId,
            String baselineSource,
            String storedBaselineLaunchId,
            String note) {
        List<Map<String, Object>> launchBlocks = new ArrayList<>();
        List<Map<String, Map<String, Object>>> cellsByLaunch = new ArrayList<>();
        Set<String> evaluators = new TreeSet<>();
        Set<String> itemIds = new LinkedHashSet<>();

        // 基线实验 id：拼到每轮链接的 baseline 参数上，点进去直接是"本轮 vs 基线"的对比视图。
        String baselineExperimentId = launches.langfuseRun(baselineId)
                .map(LaunchRepository.LangfuseRun::experimentId)
                .filter(id -> !id.isBlank())
                .orElse(null);

        for (LaunchRepository.LaunchRow row : rows) {
            Map<String, Object> status = execution.status(row.id());
            List<Map<String, Object>> items = asListOfMaps(status.get("items"));

            Map<String, Map<String, Object>> byItem = new LinkedHashMap<>();
            Map<String, List<Double>> numericByEvaluator = new LinkedHashMap<>();
            int pass = 0;
            int fail = 0;
            int unknown = 0;
            for (Map<String, Object> item : items) {
                String datasetItemId = String.valueOf(item.get("dataset_item_id"));
                itemIds.add(datasetItemId);
                String conclusion = String.valueOf(item.get("quality_conclusion"));
                switch (conclusion) {
                    case "pass" -> pass++;
                    case "fail" -> fail++;
                    default -> unknown++;
                }
                Map<String, Object> scores = new LinkedHashMap<>();
                for (Map<String, Object> evaluation : asListOfMaps(item.get("evaluations"))) {
                    String evaluatorId = String.valueOf(evaluation.get("evaluator_id"));
                    evaluators.add(evaluatorId);
                    Object value = evaluation.get("value");
                    scores.put(evaluatorId, value);
                    if (value instanceof Number number) {
                        numericByEvaluator.computeIfAbsent(evaluatorId, ignored -> new ArrayList<>())
                                .add(number.doubleValue());
                    }
                }
                Map<String, Object> cell = new LinkedHashMap<>();
                cell.put("status", item.get("status"));
                cell.put("conclusion", conclusion);
                cell.put("scores", scores);
                byItem.put(datasetItemId, cell);
            }

            Map<String, Object> block = new LinkedHashMap<>();
            block.put("launch_id", row.id());
            block.put("name", row.name());
            block.put("agent_version", row.agentVersion());
            block.put("status", status.get("status"));
            block.put("quality_conclusion", status.get("quality_conclusion"));
            block.put("pass", pass);
            block.put("fail", fail);
            block.put("unknown", unknown);
            Map<String, Object> means = new LinkedHashMap<>();
            numericByEvaluator.forEach((evaluatorId, values) ->
                    means.put(evaluatorId, round(values.stream().mapToDouble(Double::doubleValue).average().orElse(0))));
            block.put("score_means", means);
            // 对比详情链接：v4 是 experiments/results?c=<本轮实验>&baseline=<基线实验>，
            // v3 是 Bridge 返回的 dataset run 路径。未同步就明确 null，不给假链接。
            String runPath = status.get("langfuse_run_path") == null
                    ? null
                    : String.valueOf(status.get("langfuse_run_path"));
            String experimentId = status.get("langfuse_experiment_id") == null
                    ? null
                    : String.valueOf(status.get("langfuse_experiment_id"));
            String syncMode = status.get("langfuse_sync_mode") == null
                    ? null
                    : String.valueOf(status.get("langfuse_sync_mode"));
            LangfuseLinkService.Links resolved = links.linksFor(row.langfuseBaseUrl(), row.langfuseProjectId());
            if (resolved == null) {
                block.put("experiment_url", null);
                block.put("experiment_sync", syncMode == null ? "NOT_SYNCED" : syncMode);
            } else {
                Map<String, Object> linkBlock = resolved.block(
                        row.datasetId(), runPath, syncMode, experimentId, baselineExperimentId);
                block.put("experiment_url", linkBlock.get("experiment_url"));
                block.put("experiment_sync", linkBlock.get("experiment_sync"));
                block.put("experiment_id", linkBlock.get("experiment_id"));
            }
            launchBlocks.add(block);
            cellsByLaunch.add(byItem);
        }

        int baselineIndex = 0;
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i).id().equals(baselineId)) {
                baselineIndex = i;
                break;
            }
        }

        List<Map<String, Object>> itemRows = new ArrayList<>();
        List<String> regressed = new ArrayList<>();
        List<String> improved = new ArrayList<>();
        List<String> newlyUnknown = new ArrayList<>();
        for (String datasetItemId : itemIds) {
            Map<String, Object> baselineCell = cellsByLaunch.get(baselineIndex).get(datasetItemId);
            String baselineConclusion = baselineCell == null
                    ? "unknown"
                    : String.valueOf(baselineCell.get("conclusion"));

            List<Map<String, Object>> cells = new ArrayList<>();
            for (int i = 0; i < rows.size(); i++) {
                Map<String, Object> cell = cellsByLaunch.get(i).get(datasetItemId);
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("launch_id", rows.get(i).id());
                entry.put("status", cell == null ? null : cell.get("status"));
                String conclusion = cell == null ? "unknown" : String.valueOf(cell.get("conclusion"));
                entry.put("conclusion", conclusion);
                entry.put("scores", cell == null ? Map.of() : cell.get("scores"));
                entry.put("delta", i == baselineIndex ? "baseline" : delta(baselineConclusion, conclusion));
                cells.add(entry);

                if (i != baselineIndex) {
                    String change = delta(baselineConclusion, conclusion);
                    if ("regressed".equals(change) && !regressed.contains(datasetItemId)) {
                        regressed.add(datasetItemId);
                    }
                    if ("improved".equals(change) && !improved.contains(datasetItemId)) {
                        improved.add(datasetItemId);
                    }
                    if ("unknown".equals(change) && !"unknown".equals(baselineConclusion)
                            && !newlyUnknown.contains(datasetItemId)) {
                        newlyUnknown.add(datasetItemId);
                    }
                }
            }

            Map<String, Object> itemRow = new LinkedHashMap<>();
            itemRow.put("dataset_item_id", datasetItemId);
            itemRow.put("cells", cells);
            itemRows.add(itemRow);
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("regressed", regressed);
        summary.put("improved", improved);
        summary.put("newly_unknown", newlyUnknown);
        summary.put("evaluators", new ArrayList<>(evaluators));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("agent_id", rows.get(0).agentId());
        result.put("dataset_name", rows.get(0).datasetName());
        result.put("snapshot_digest", rows.get(0).snapshotDigest());
        result.put("environment", rows.get(0).environment());
        result.put("baseline_launch_id", baselineId);
        result.put("baseline_source", baselineSource);
        result.put("stored_baseline_launch_id", storedBaselineLaunchId);
        if (note != null) {
            result.put("baseline_note", note);
        }
        // 去 Langfuse 多选对比的入口：深链只能带一对（baseline + candidate），
        // 三方以上要在那边的实验列表里勾选，给它一个直达链接省一次找路。
        LangfuseLinkService.Links resolved =
                links.linksFor(rows.get(0).langfuseBaseUrl(), rows.get(0).langfuseProjectId());
        result.put("langfuse_project_url", resolved == null ? null : resolved.projectUrl());
        result.put("launches", launchBlocks);
        result.put("items", itemRows);
        result.put("summary", summary);
        return result;
    }

    /**
     * 条目相对基线的变化。
     *
     * <p>`unknown` 不能被当成"变好了"或"变坏了"：它表示证据不足，
     * 和 pass/fail 是不同维度，所以单独给一个标签，让页面能提示"这条这次没测出来"。
     */
    static String delta(String baseline, String candidate) {
        if (baseline == null || candidate == null) {
            return "unknown";
        }
        if (baseline.equals(candidate)) {
            return "same";
        }
        if ("pass".equals(baseline) && "fail".equals(candidate)) {
            return "regressed";
        }
        if ("fail".equals(baseline) && "pass".equals(candidate)) {
            return "improved";
        }
        return "unknown";
    }

    private static double round(double value) {
        return Math.round(value * 1000d) / 1000d;
    }

    private Map<String, Object> readManifest(String json) {
        try {
            return mapper.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {
            });
        } catch (Exception e) {
            throw new IllegalStateException("Manifest 不可解析", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asListOfMaps(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Object raw : list) {
            if (raw instanceof Map<?, ?> map) {
                rows.add((Map<String, Object>) map);
            }
        }
        return rows;
    }
}
