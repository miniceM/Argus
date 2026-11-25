package com.argus.demo;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * OTel 装配：OTLP/HTTP + protobuf，默认发往本地 Bridge 的 `/api/v1/otlp/projections`。
 *
 * <p>两个刻意的选择：
 * <ul>
 *   <li>{@code BatchSpanProcessor} 的调度间隔压到 200ms，并在每次请求后 {@code forceFlush}——
 *       否则刚生成的 trace 在 Langfuse 里查不到，会被误判成"上报失败"；</li>
 *   <li>Resource 带上 service/deployment.environment/release，Langfuse 用它做过滤维度。</li>
 * </ul>
 */
@Configuration
public class TracingConfig {

    @Bean(destroyMethod = "close")
    public SdkTracerProvider tracerProvider(
            @Value("${demo.otel.endpoint}") String endpoint,
            @Value("${demo.otel.timeout-ms:10000}") long timeoutMs,
            @Value("${demo.env:poc}") String environment,
            @Value("${demo.release:demo-java}") String release) {

        OtlpHttpSpanExporter exporter = OtlpHttpSpanExporter.builder()
                .setEndpoint(endpoint)
                .setTimeout(Duration.ofMillis(timeoutMs))
                .build();

        Resource resource = Resource.getDefault()
                .merge(Resource.create(Attributes.builder()
                        .put("service.name", "argus-demo-java")
                        .put("service.version", release)
                        .put("deployment.environment", environment)
                        .build()));

        return SdkTracerProvider.builder()
                .setResource(resource)
                .addSpanProcessor(BatchSpanProcessor.builder(exporter)
                        .setScheduleDelay(Duration.ofMillis(200))
                        .setMaxExportBatchSize(512)
                        .build())
                .build();
    }

    @Bean
    public OpenTelemetry openTelemetry(SdkTracerProvider tracerProvider) {
        return OpenTelemetrySdk.builder()
                .setTracerProvider(tracerProvider)
                .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
                .build();
    }
}
