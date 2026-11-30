package com.argus.bridge;

import com.argus.bridge.model.BridgeHealth;
import com.argus.bridge.model.CandidateList;
import com.argus.bridge.model.ConnectionView;
import com.argus.bridge.model.DatasetRunSync;
import com.argus.bridge.model.DatasetSnapshot;
import com.argus.bridge.model.LangfuseCredentials;
import com.argus.bridge.model.ObservationList;
import com.argus.bridge.model.ScoreList;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * langfuse-bridge 的 HTTP 客户端。
 *
 * <p>本类只做协议转换与错误归一：把桥接层的 error 信封映射成 {@link BridgeException}，
 * 不做重试、不做缓存、不解释业务字段。
 */
@Component
public class LangfuseBridgeClient {

    private final RestClient rest;
    private final ObjectMapper mapper;

    public LangfuseBridgeClient(RestClient langfuseBridgeRestClient, ObjectMapper mapper) {
        this.rest = langfuseBridgeRestClient;
        this.mapper = mapper;
    }

    public BridgeHealth upstreamHealth() {
        return get(URI.create("/healthz"), BridgeHealth.class, null);
    }

    public ConnectionView connection() {
        return connection(null);
    }

    public ConnectionView connection(LangfuseCredentials credentials) {
        return get(URI.create("/api/v1/connection"), ConnectionView.class, credentials);
    }

    public DatasetSnapshot dataset(String name, String version) {
        return dataset(name, version, null);
    }

    public DatasetSnapshot dataset(String name, String version, LangfuseCredentials credentials) {
        UriComponentsBuilder builder = UriComponentsBuilder.fromPath("/api/v1/datasets/{name}");
        if (version != null && !version.isBlank()) {
            builder.queryParam("version", version);
        }
        URI uri = builder.buildAndExpand(name).encode().toUri();
        return get(uri, DatasetSnapshot.class, credentials);
    }

    public ScoreList scores(String traceId, String observationId, String name, String source, Integer limit) {
        return scores(traceId, observationId, name, source, limit, null);
    }

    public ScoreList scores(
            String traceId, String observationId, String name, String source, Integer limit,
            LangfuseCredentials credentials) {
        UriComponentsBuilder builder = UriComponentsBuilder.fromPath("/api/v1/scores")
                .queryParam("trace_id", traceId);
        if (observationId != null && !observationId.isBlank()) {
            builder.queryParam("observation_id", observationId);
        }
        if (name != null && !name.isBlank()) {
            builder.queryParam("name", name);
        }
        if (source != null && !source.isBlank()) {
            builder.queryParam("source", source);
        }
        if (limit != null) {
            builder.queryParam("limit", limit);
        }
        return get(builder.build().encode().toUri(), ScoreList.class, credentials);
    }

    public CandidateList candidates(String environment) {
        return candidates(environment, null);
    }

    public CandidateList candidates(String environment, LangfuseCredentials credentials) {
        URI uri = UriComponentsBuilder.fromPath("/api/v1/managed-score-candidates")
                .queryParam("environment", environment)
                .build()
                .encode()
                .toUri();
        return get(uri, CandidateList.class, credentials);
    }

    public ObservationList observations(String traceId, Integer limit) {
        return observations(traceId, limit, null);
    }

    public ObservationList observations(String traceId, Integer limit, LangfuseCredentials credentials) {
        UriComponentsBuilder builder = UriComponentsBuilder.fromPath("/api/v1/observations")
                .queryParam("trace_id", traceId);
        if (limit != null) {
            builder.queryParam("limit", limit);
        }
        return get(builder.build().encode().toUri(), ObservationList.class, credentials);
    }

    /**
     * 把一次评测同步为 Langfuse Dataset Run（trace + run item 都由 Bridge 落库）。
     *
     * <p>Body 用 Map 而不是 DTO：这是"同步请求"的传输形态，字段由 Bridge 校验并回报
     * （`items_linked/skipped/failed`），Java 侧不需要再定义一套同名模型。
     */
    public DatasetRunSync syncDatasetRun(java.util.Map<String, Object> body) {
        return syncDatasetRun(body, null);
    }

    /**
     * 带凭据同步：Bridge 不再读环境变量，凭据必须随请求透传。
     *
     * <p>`credentials` 为 null 只在"旧调用方/测试"里出现，Bridge 会明确 400。
     */
    public DatasetRunSync syncDatasetRun(java.util.Map<String, Object> body, LangfuseCredentials credentials) {
        RestClient.RequestBodySpec spec = rest.post()
                .uri("/api/v1/dataset-runs")
                .contentType(MediaType.APPLICATION_JSON);
        if (credentials != null) {
            spec = spec.header("X-Langfuse-Base-Url", credentials.baseUrl())
                    .header("X-Langfuse-Public-Key", credentials.publicKey())
                    .header("X-Langfuse-Secret-Key", credentials.secretKey());
            if (credentials.projectId() != null && !credentials.projectId().isBlank()) {
                spec = spec.header("X-Langfuse-Project-Id", credentials.projectId());
            }
        }
        return spec.body(body)
                .retrieve()
                .onStatus(HttpStatusCode::isError, (request, response) -> {
                    throw translate(response);
                })
                .body(DatasetRunSync.class);
    }

    private <T> T get(URI uri, Class<T> type, LangfuseCredentials credentials) {
        RestClient.RequestHeadersSpec<?> spec = rest.get().uri(uri);
        if (credentials != null) {
            spec = spec.header("X-Langfuse-Base-Url", credentials.baseUrl())
                    .header("X-Langfuse-Public-Key", credentials.publicKey())
                    .header("X-Langfuse-Secret-Key", credentials.secretKey());
            if (credentials.projectId() != null && !credentials.projectId().isBlank()) {
                spec = spec.header("X-Langfuse-Project-Id", credentials.projectId());
            }
        }
        return spec
                .retrieve()
                .onStatus(HttpStatusCode::isError, (request, response) -> {
                    throw translate(response);
                })
                .body(type);
    }

    private BridgeException translate(ClientHttpResponse response) throws IOException {
        int status = response.getStatusCode().value();
        String code = status >= 500 ? "BRIDGE_UNAVAILABLE" : "BRIDGE_REJECTED";
        String message = "bridge 返回 HTTP " + status;
        try (InputStream body = response.getBody()) {
            byte[] raw = body.readAllBytes();
            if (raw.length > 0) {
                JsonNode error = mapper.readTree(raw).path("error");
                if (error.hasNonNull("code")) {
                    code = error.get("code").asText();
                }
                if (error.hasNonNull("message")) {
                    message = error.get("message").asText();
                }
            }
        } catch (Exception ignored) {
            // 解析失败时保留 HTTP 状态推出的默认文案，不抛二次异常。
        }
        return new BridgeException(code, message, status);
    }
}
