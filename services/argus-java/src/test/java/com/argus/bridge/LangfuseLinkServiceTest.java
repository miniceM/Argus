package com.argus.bridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.argus.bridge.model.ConnectionView;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 深链生成：URL 形状、编码、缓存与"取不到就返回 null"。 */
class LangfuseLinkServiceTest {

    @Test
    @DisplayName("按 project 拼 trace / dataset 链接，并去掉 base_url 末尾斜杠")
    void buildsUrls() {
        LangfuseBridgeClient bridge = mock(LangfuseBridgeClient.class);
        when(bridge.connection()).thenReturn(new ConnectionView(
                true, "proj-1", "https://jp.cloud.langfuse.com/", "2026-11-25T08:00:00Z"));
        LangfuseLinkService service = new LangfuseLinkService(bridge);

        LangfuseLinkService.Links links = service.links();

        assertThat(links.traceUrl("abc123"))
                .isEqualTo("https://jp.cloud.langfuse.com/project/proj-1/traces/abc123");
        assertThat(links.datasetUrl("argus java/smoke"))
                .isEqualTo("https://jp.cloud.langfuse.com/project/proj-1/datasets/argus%20java%2Fsmoke");
        assertThat(links.traceUrl(null)).isNull();
    }

    @Test
    @DisplayName("60 秒内复用缓存，不重复请求 Bridge")
    void caches() {
        LangfuseBridgeClient bridge = mock(LangfuseBridgeClient.class);
        when(bridge.connection()).thenReturn(
                new ConnectionView(true, "proj-1", "https://lf.example.com", "now"));
        LangfuseLinkService service = new LangfuseLinkService(bridge);

        service.links();
        service.links();

        verify(bridge, times(1)).connection();
    }

    @Test
    @DisplayName("未验证成功或 Bridge 抛错时返回 null，不抛给调用方")
    void returnsNullWhenUnavailable() {
        LangfuseBridgeClient unverified = mock(LangfuseBridgeClient.class);
        when(unverified.connection()).thenReturn(new ConnectionView(false, null, null, "now"));
        assertThat(new LangfuseLinkService(unverified).links()).isNull();

        LangfuseBridgeClient broken = mock(LangfuseBridgeClient.class);
        when(broken.connection()).thenThrow(new IllegalStateException("bridge down"));
        assertThat(new LangfuseLinkService(broken).links()).isNull();
    }
}
