package com.argus.execution;

import com.argus.common.ApiException;
import com.argus.launch.LaunchRepository;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * 发布门禁：fail-closed。
 *
 * <p>判定顺序（把不满足的理由**全部**列出，而不是遇到第一条就返回，便于一次修完）：
 * <ol>
 *   <li>候选轮必须终态（跑都没跑完不能放行）；</li>
 *   <li>必须有基线，且基线也终态；</li>
 *   <li>必须可比（同 Agent / 同数据集快照 / 同环境 / 同指标集合）；</li>
 *   <li>候选轮质量结论必须是 pass；</li>
 *   <li>不允许相对基线回归；</li>
 *   <li>不允许新出现的 unknown（证据不足）。</li>
 * </ol>
 *
 * <p>为什么 unknown 也拦：门禁存在的意义就是"没证据不许放行"，把未知当通过等于取消门禁。
 * 这也是 Python 版 `blocks_release` 的语义。
 */
@Service
public class ReleaseGateService {

    public static final String PASSED = "PASSED";
    public static final String BLOCKED = "BLOCKED";

    private static final Set<String> TERMINAL = Set.of("COMPLETED", "PARTIAL_FAILED", "FAILED");

    /** 只要求候选轮；基线不传时用该 Agent+环境的固化基线。 */
    public record Request(
            @JsonProperty("candidate_launch_id") String candidateLaunchId,
            @JsonProperty("baseline_launch_id") String baselineLaunchId) {
    }

    private final LaunchRepository launches;
    private final BaselineService baselines;
    private final LaunchComparisonService comparisons;
    private final ReleaseGateRepository gates;
    private final ObjectMapper mapper;

    public ReleaseGateService(
            LaunchRepository launches,
            BaselineService baselines,
            LaunchComparisonService comparisons,
            ReleaseGateRepository gates,
            ObjectMapper mapper) {
        this.launches = launches;
        this.baselines = baselines;
        this.comparisons = comparisons;
        this.gates = gates;
        this.mapper = mapper;
    }

    public Map<String, Object> evaluate(Request request) {
        if (request == null || request.candidateLaunchId() == null || request.candidateLaunchId().isBlank()) {
            throw ApiException.badRequest("CANDIDATE_REQUIRED", "必须指定 candidate_launch_id");
        }
        LaunchRepository.LaunchRow candidate = launches
                .findById(request.candidateLaunchId())
                .orElseThrow(() -> ApiException.notFound(
                        "LAUNCH_NOT_FOUND", "Launch 不存在: " + request.candidateLaunchId()));

        String requestedBaseline = blankToNull(request.baselineLaunchId());
        String baselineId = requestedBaseline != null
                ? requestedBaseline
                : baselines.baselineLaunchId(candidate.agentId(), candidate.environment());
        LaunchRepository.LaunchRow baseline =
                baselineId == null ? null : launches.findById(baselineId).orElse(null);

        List<String> reasons = new ArrayList<>();
        Map<String, Object> comparison = null;

        if (!TERMINAL.contains(candidate.status())) {
            reasons.add("CANDIDATE_NOT_TERMINAL: 候选轮状态为 " + candidate.status() + "，尚未跑完");
        } else if (requestedBaseline == null && baselineId == null) {
            reasons.add("NO_BASELINE: " + candidate.agentId() + "/" + candidate.environment() + " 没有可用基线");
        } else if (baseline == null) {
            reasons.add("BASELINE_NOT_FOUND: 基线 " + baselineId + " 不存在");
        } else if (!TERMINAL.contains(baseline.status())) {
            reasons.add("BASELINE_NOT_TERMINAL: 基线状态为 " + baseline.status());
        } else if (baseline.id().equals(candidate.id())) {
            // 候选就是基线：没有"新版本"可比，横评接口也会因重复选择而报错。
            // 门禁在这里必须明确拦截，而不是拿旧基线给自己放行。
            reasons.add("SAME_AS_BASELINE: 候选轮就是基线本身，没有新的发布证据");
        } else {
            List<String> incomparable = comparisons.checkComparability(List.of(baseline.id(), candidate.id()));
            if (!incomparable.isEmpty()) {
                reasons.add("NOT_COMPARABLE");
                reasons.addAll(incomparable);
            } else {
                if (!"pass".equals(candidate.qualityConclusion())) {
                    reasons.add("QUALITY_" + upper(candidate.qualityConclusion())
                            + ": 候选轮质量结论为 " + candidate.qualityConclusion());
                }
                comparison = comparisons.compare(new LaunchComparisonService.Request(
                        List.of(baseline.id(), candidate.id()), baseline.id()));
                Map<String, Object> summary = asMap(comparison.get("summary"));
                List<String> regressed = asStrings(summary.get("regressed"));
                List<String> newlyUnknown = asStrings(summary.get("newly_unknown"));
                if (!regressed.isEmpty()) {
                    reasons.add("REGRESSED: " + regressed);
                }
                if (!newlyUnknown.isEmpty()) {
                    reasons.add("NEWLY_UNKNOWN: " + newlyUnknown);
                }
            }
        }

        String decision = reasons.isEmpty() ? PASSED : BLOCKED;
        String id = UUID.randomUUID().toString();
        gates.insert(new ReleaseGateRepository.GateRow(
                id,
                candidate.agentId(),
                candidate.environment(),
                candidate.id(),
                baseline == null ? null : baseline.id(),
                candidate.snapshotDigest(),
                decision,
                writeJson(reasons),
                OffsetDateTime.now(ZoneOffset.UTC)));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("gate_id", id);
        result.put("decision", decision);
        result.put("reasons", reasons);
        result.put("agent_id", candidate.agentId());
        result.put("environment", candidate.environment());
        result.put("candidate_launch_id", candidate.id());
        result.put("baseline_launch_id", baseline == null ? null : baseline.id());
        result.put("snapshot_digest", candidate.snapshotDigest());
        result.put("candidate_quality_conclusion", candidate.qualityConclusion());
        if (comparison != null) {
            result.put("comparison", comparison);
        }
        return result;
    }

    public Map<String, Object> get(String id) {
        ReleaseGateRepository.GateRow row = gates
                .findById(id)
                .orElseThrow(() -> ApiException.notFound("RELEASE_GATE_NOT_FOUND", "门禁记录不存在: " + id));
        return view(row);
    }

    public Map<String, Object> list(String agentId, String environment, int limit) {
        List<Map<String, Object>> rows = gates.list(agentId, environment, limit).stream()
                .map(this::view)
                .toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("count", rows.size());
        body.put("gates", rows);
        return body;
    }

    private Map<String, Object> view(ReleaseGateRepository.GateRow row) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("gate_id", row.id());
        body.put("agent_id", row.agentId());
        body.put("environment", row.environment());
        body.put("candidate_launch_id", row.candidateLaunchId());
        body.put("baseline_launch_id", row.baselineLaunchId());
        body.put("snapshot_digest", row.snapshotDigest());
        body.put("decision", row.decision());
        body.put("reasons", readJson(row.reasonsJson()));
        body.put("created_at", row.createdAt());
        return body;
    }

    private static String upper(String value) {
        return value == null ? "UNKNOWN" : value.toUpperCase(Locale.ROOT);
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static List<String> asStrings(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<String> rows = new ArrayList<>();
        for (Object raw : list) {
            rows.add(String.valueOf(raw));
        }
        return rows;
    }

    private String writeJson(Object payload) {
        try {
            return mapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException("门禁理由序列化失败", e);
        }
    }

    private Object readJson(String json) {
        try {
            return mapper.readValue(json, new TypeReference<List<Object>>() {
            });
        } catch (Exception e) {
            return List.of();
        }
    }
}
