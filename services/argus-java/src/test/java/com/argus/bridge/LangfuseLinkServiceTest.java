package com.argus.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 深链生成：URL 形状、编码，以及"本轮没绑定就返回 null"。 */
class LangfuseLinkServiceTest {

    private final LangfuseLinkService service = new LangfuseLinkService();

    @Test
    @DisplayName("按本轮绑定的 project 拼 trace / dataset 链接，并去掉 base_url 末尾斜杠")
    void buildsUrls() {
        LangfuseLinkService.Links links =
                service.linksFor("https://jp.cloud.langfuse.com/", "proj-1");

        assertThat(links.traceUrl("abc123"))
                .isEqualTo("https://jp.cloud.langfuse.com/project/proj-1/traces/abc123");
        // 数据集用 id（不是名字）：名字路径在 Langfuse v3 上是空页面
        assertThat(links.datasetUrl("cmwvtipt4003kad0gb0kkqzgi"))
                .isEqualTo("https://jp.cloud.langfuse.com/project/proj-1/datasets/cmwvtipt4003kad0gb0kkqzgi");
        assertThat(links.traceUrl(null)).isNull();
    }

    @Test
    @DisplayName("本轮没绑定（缺 base_url / project_id）时返回 null，不抛给调用方")
    void returnsNullWhenNotBound() {
        assertThat(service.linksFor(null, "proj-1")).isNull();
        assertThat(service.linksFor("https://lf.example.com", null)).isNull();
        assertThat(service.linksFor("  ", "proj-1")).isNull();
        assertThat(service.linksFor("https://lf.example.com", " ")).isNull();
    }

    @Test
    @DisplayName("v4 实验链接：experiments/results?c=<实验 id>，带基线时拼 baseline")
    void buildsExperimentUrlWithBaseline() {
        LangfuseLinkService.Links links = new LangfuseLinkService.Links("http://10.102.0.70:13000", "proj-1");

        java.util.Map<String, Object> withBaseline =
                links.block("ds-1", null, "EXPERIMENT", "4a770df3b99ac227", "d67ff388dce8cefc");
        assertThat(withBaseline.get("experiment_url")).isEqualTo(
                "http://10.102.0.70:13000/project/proj-1/experiments/results"
                        + "?c=4a770df3b99ac227&baseline=d67ff388dce8cefc");
        assertThat(withBaseline.get("experiment_sync")).isEqualTo("SYNCED");
        assertThat(withBaseline.get("baseline_experiment_id")).isEqualTo("d67ff388dce8cefc");

        // 基线就是自己时不加 baseline（对比自己没有意义），但要标出来由前端换文案
        java.util.Map<String, Object> selfBaseline =
                links.block("ds-1", null, "EXPERIMENT", "4a770df3b99ac227", "4a770df3b99ac227");
        assertThat(selfBaseline.get("experiment_url"))
                .isEqualTo("http://10.102.0.70:13000/project/proj-1/experiments/results?c=4a770df3b99ac227");
        assertThat(selfBaseline.get("is_baseline")).isEqualTo(true);
        assertThat(withBaseline.get("is_baseline")).isEqualTo(false);
    }

    @Test
    @DisplayName("v3 走 Bridge 给的 run 路径；未同步时不给链接")
    void buildsRunPathOrNull() {
        LangfuseLinkService.Links links = new LangfuseLinkService.Links("https://lf.example.com", "proj-1");

        java.util.Map<String, Object> legacy =
                links.block("ds-1", "/project/proj-1/datasets/ds-1/runs/run-9", "DATASET_RUN", "abc", null);
        assertThat(legacy.get("experiment_url"))
                .isEqualTo("https://lf.example.com/project/proj-1/datasets/ds-1/runs/run-9");

        java.util.Map<String, Object> none = links.block("ds-1", null, "TRACES_ONLY", null, null);
        assertThat(none.get("experiment_url")).isNull();
        assertThat(none.get("experiment_sync")).isEqualTo("TRACES_ONLY");
        assertThat(none.get("experiment_note")).isNotNull();
    }
}
