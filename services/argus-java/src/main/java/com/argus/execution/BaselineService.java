package com.argus.execution;

import com.argus.common.ApiException;
import com.argus.launch.LaunchRepository;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * 基线绑定与读取。
 *
 * <p>为什么需要它：横评每次手工勾选"谁是基线"，口径会随人漂移；把
 * **Agent + 环境 → 当前基线** 固化下来，多轮对比才有稳定参照物。
 *
 * <p>允许把失败的一轮设为基线（"以坏为参照看是否修好"是合理用法），
 * 但必须已经跑完（终态），不能指向还在排队的任务。
 */
@Service
public class BaselineService {

    private static final Set<String> TERMINAL = Set.of("COMPLETED", "FAILED", "PARTIAL_FAILED", "CANCELLED");

    private final BaselineRepository baselines;
    private final LaunchRepository launches;

    public BaselineService(BaselineRepository baselines, LaunchRepository launches) {
        this.baselines = baselines;
        this.launches = launches;
    }

    public Map<String, Object> set(String agentId, String environment, String launchId) {
        LaunchRepository.LaunchRow launch = launches.findById(launchId).orElseThrow(
                () -> ApiException.notFound("LAUNCH_NOT_FOUND", "Launch 不存在: " + launchId));
        if (!launch.agentId().equals(agentId)) {
            throw ApiException.conflict(
                    "BASELINE_AGENT_MISMATCH",
                    "该 Launch 属于 " + launch.agentId() + "，不能设为 " + agentId + " 的基线");
        }
        if (!launch.environment().equals(environment)) {
            throw ApiException.conflict(
                    "BASELINE_ENVIRONMENT_MISMATCH",
                    "该 Launch 环境是 " + launch.environment() + "，与请求的 " + environment + " 不一致");
        }
        if (!TERMINAL.contains(launch.status())) {
            throw ApiException.conflict(
                    "BASELINE_NOT_TERMINAL", "只有已结束的 Launch 可以设基线，当前为 " + launch.status());
        }

        baselines.upsert(agentId, environment, launchId);
        return view(new BaselineRepository.BaselineRow(
                agentId, environment, launchId, OffsetDateTime.now(ZoneOffset.UTC)));
    }

    /** 读取当前基线；未设置时返回 {@code {"baseline": null}}，不报 404。 */
    public Map<String, Object> get(String agentId, String environment) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("agent_id", agentId);
        body.put("environment", environment);
        body.put("baseline", baselines.find(agentId, environment).map(this::view).orElse(null));
        return body;
    }

    /** 列表页一次性拿全量，避免每行各查一次。 */
    public Map<String, Object> list(String environment) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (BaselineRepository.BaselineRow row : baselines.list(environment)) {
            rows.add(view(row));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("environment", environment);
        body.put("baselines", rows);
        return body;
    }

    public Map<String, Object> clear(String agentId, String environment) {
        boolean deleted = baselines.delete(agentId, environment) > 0;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("agent_id", agentId);
        body.put("environment", environment);
        body.put("deleted", deleted);
        return body;
    }

    /** 供横评复用：当前基线指向的 Launch（可能已被删除）。 */
    public String baselineLaunchId(String agentId, String environment) {
        return baselines.find(agentId, environment).map(BaselineRepository.BaselineRow::launchId).orElse(null);
    }

    /**
     * 基线那一轮的 Langfuse 实验 id（没有基线、或基线还没同步时为空）。
     *
     * <p>用途：跳 Langfuse 时带 `baseline=...`，打开就是"当前评测 vs 基线"的对比页，
     * 省掉在 Langfuse 里再手选一次参照物。
     */
    public String baselineExperimentId(String agentId, String environment) {
        String launchId = baselineLaunchId(agentId, environment);
        if (launchId == null) {
            return null;
        }
        return launches.langfuseRun(launchId)
                .map(LaunchRepository.LangfuseRun::experimentId)
                .filter(id -> !id.isBlank())
                .orElse(null);
    }

    private Map<String, Object> view(BaselineRepository.BaselineRow row) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("agent_id", row.agentId());
        view.put("environment", row.environment());
        view.put("launch_id", row.launchId());
        view.put("updated_at", row.updatedAt());
        launches.findById(row.launchId()).ifPresentOrElse(
                launch -> {
                    view.put("name", launch.name());
                    view.put("agent_version", launch.agentVersion());
                    view.put("status", launch.status());
                    view.put("quality_conclusion", launch.qualityConclusion());
                    view.put("dataset_name", launch.datasetName());
                    view.put("snapshot_digest", launch.snapshotDigest());
                },
                // 基线指向的 Launch 被删（或换了库）时明确标出来，而不是假装有基线。
                () -> view.put("missing", true));
        return view;
    }
}
