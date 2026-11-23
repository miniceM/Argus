package com.argus.runtime;

import com.argus.common.ApiException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 当前 Runner 的执行身份，写入每个 Manifest 的 `runner` 块。
 *
 * <p>为什么必须拒绝 `dev` / `latest` / 空值：Manifest 的用途是"事后能复现"。
 * 如果身份是一个会漂移的标签，冻结就只是心理安慰。这一点与 Python 侧
 * {@code runner_identity.validate_runner_identity} 保持一致。
 *
 * <p>额外记录 {@code runtime = java}：跨语言迁移期间，这是"这批证据由哪套实现产生"
 * 的唯一可靠标记，比较时不应跨越它。
 */
@Component
public class RunnerIdentity {

    private static final String MAPPING_ENGINE_VERSION = "sha256-mapping-engine-v1";
    private static final Set<String> UNRELIABLE_BUILD_IDS =
            Set.of("", "dev", "development", "latest", "unknown", "none", "null");

    private final String runnerVersion;
    private final String buildId;
    private final String runtime;

    public RunnerIdentity(
            @Value("${argus.runner.version:0.1.0-java}") String runnerVersion,
            @Value("${argus.runner.build-id:}") String buildId,
            @Value("${argus.runner.runtime:java}") String runtime) {
        this.runnerVersion = runnerVersion == null ? "" : runnerVersion.strip();
        this.buildId = buildId == null ? "" : buildId.strip();
        this.runtime = runtime == null ? "java" : runtime.strip();
    }

    public boolean reliable() {
        return !runnerVersion.isEmpty()
                && !buildId.isEmpty()
                && !UNRELIABLE_BUILD_IDS.contains(buildId.toLowerCase(Locale.ROOT));
    }

    /** 冻结前调用：身份不可靠直接拒绝创建，不产生"看起来已冻结"的脏数据。 */
    public Map<String, Object> requireReliable() {
        if (!reliable()) {
            throw ApiException.conflict(
                    "RUNNER_IDENTITY_UNAVAILABLE",
                    "Runner 身份不可用（build_id='" + buildId + "'），拒绝冻结 Launch；"
                            + "请通过 ARGUS_BUILD_ID 注入真实构建标识");
        }
        return payload();
    }

    public Map<String, Object> payload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("runner_version", runnerVersion);
        payload.put("build_id", buildId);
        payload.put("mapping_engine_version", MAPPING_ENGINE_VERSION);
        payload.put("runtime", runtime);
        return payload;
    }
}
