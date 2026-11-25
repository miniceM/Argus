package com.argus.bridge;

import com.argus.bridge.model.ConnectionView;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 生成 Langfuse 深链（trace / dataset），供前端"跳过去看详情"。
 *
 * <p>取的是 Bridge 当前配置的 project（`/connection` 返回的 `project_id` + `base_url`）——
 * 两者都是标识而非密钥，可以安全地进响应。注意这是**单一项目**口径：Java 侧还没有
 * "每个 Agent 绑定自己的 Langfuse 项目"，多项目场景需要先补 Agent 级绑定。
 *
 * <p>链接拿不到不算错误：Bridge 挂了或没配凭据时返回 null，页面只是少一个跳转，
 * 不能因为"看不了详情"就让评测详情接口失败。
 */
@Service
public class LangfuseLinkService {

    private static final Logger log = LoggerFactory.getLogger(LangfuseLinkService.class);
    private static final long TTL_MILLIS = 60_000L;

    /** 可安全公开的定位信息。baseUrl 末尾不带斜杠。 */
    public record Links(String baseUrl, String projectId) {

        public String traceUrl(String traceId) {
            if (traceId == null || traceId.isBlank()) {
                return null;
            }
            return baseUrl + "/project/" + projectId + "/traces/" + traceId;
        }

        /**
         * 数据集详情按 **dataset_id** 拼（与 Python `build_dataset_run_url` 一致）。
         * 用名字拼出来的路径在 Langfuse v3 上会落到空页面——这是实测过的坑。
         */
        public String datasetUrl(String datasetId) {
            if (datasetId == null || datasetId.isBlank()) {
                return null;
            }
            String encoded = URLEncoder.encode(datasetId, StandardCharsets.UTF_8).replace("+", "%20");
            return baseUrl + "/project/" + projectId + "/datasets/" + encoded;
        }

        /**
         * @param runPath Bridge 返回的 run 相对路径（`/project/{pid}/datasets/{id}/runs/{run}`），
         *                未同步时为 null —— 此时不给链接，而不是给一个假地址。
         */
        public Map<String, Object> block(String datasetId, String runPath, String syncMode) {
            boolean hasRun = runPath != null && !runPath.isBlank();
            Map<String, Object> block = new LinkedHashMap<>();
            block.put("base_url", baseUrl);
            block.put("project_id", projectId);
            block.put("project_url", baseUrl + "/project/" + projectId);
            block.put("dataset_url", datasetUrl(datasetId));
            block.put("experiment_url", hasRun ? baseUrl + runPath : null);
            String mode = hasRun ? "SYNCED" : (syncMode == null || syncMode.isBlank() ? "NOT_SYNCED" : syncMode);
            block.put("experiment_sync", mode);
            if ("TRACES_ONLY".equals(mode)) {
                block.put("experiment_note",
                        "该 Langfuse 已移除 dataset run 接口（v4），trace 已写入但没有对比详情页可跳");
            }
            return block;
        }
    }

    private final LangfuseBridgeClient bridge;
    private volatile Links cached;
    private volatile long expiresAt;

    public LangfuseLinkService(LangfuseBridgeClient bridge) {
        this.bridge = bridge;
    }

    /**
     * 当前可用的深链信息；不可用时返回 {@code null}。
     *
     * <p>缓存 60 秒：详情页/对比页每次都会问，但 Langfuse 项目在运行期几乎不变，
     * 不必每个请求都打一次 Bridge。
     */
    public Links links() {
        long now = System.currentTimeMillis();
        Links snapshot = cached;
        if (snapshot != null && now < expiresAt) {
            return snapshot;
        }
        try {
            ConnectionView view = bridge.connection();
            if (view == null || !view.verified() || view.baseUrl() == null || view.projectId() == null) {
                // 未验证成功就不要拼链接：拼出来也是 404，比不给更误导。
                cached = null;
                expiresAt = now + TTL_MILLIS;
                return null;
            }
            String base = view.baseUrl().endsWith("/")
                    ? view.baseUrl().substring(0, view.baseUrl().length() - 1)
                    : view.baseUrl();
            Links resolved = new Links(base, view.projectId());
            cached = resolved;
            expiresAt = now + TTL_MILLIS;
            return resolved;
        } catch (RuntimeException e) {
            log.debug("解析 Langfuse 深链失败（不影响主流程）: {}", e.getMessage());
            cached = null;
            expiresAt = now + TTL_MILLIS;
            return null;
        }
    }
}
