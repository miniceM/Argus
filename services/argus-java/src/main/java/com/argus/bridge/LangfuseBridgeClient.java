package com.argus.bridge;

import com.argus.bridge.model.CandidateList;
import com.argus.bridge.model.ConnectionView;
import com.argus.bridge.model.DatasetSnapshot;
import com.argus.bridge.model.ObservationList;
import com.argus.bridge.model.ScoreList;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import org.springframework.http.HttpStatusCode;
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

    public ConnectionView connection() {
        return get(URI.create("/api/v1/connection"), ConnectionView.class);
    }

    public DatasetSnapshot dataset(String name, String version) {
        UriComponentsBuilder builder = UriComponentsBuilder.fromPath("/api/v1/datasets/{name}");
        if (version != null && !version.isBlank()) {
            builder.queryParam("version", version);
        }
        URI uri = builder.buildAndExpand(name).encode().toUri();
        return get(uri, DatasetSnapshot.class);
    }

    public ScoreList scores(String traceId, String observationId, String name, String source, Integer limit) {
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
        return get(builder.build().encode().toUri(), ScoreList.class);
    }

    public CandidateList candidates(String environment) {
        URI uri = UriComponentsBuilder.fromPath("/api/v1/managed-score-candidates")
                .queryParam("environment", environment)
                .build()
                .encode()
                .toUri();
        return get(uri, CandidateList.class);
    }

    public ObservationList observations(String traceId, Integer limit) {
        UriComponentsBuilder builder = UriComponentsBuilder.fromPath("/api/v1/observations")
                .queryParam("trace_id", traceId);
        if (limit != null) {
            builder.queryParam("limit", limit);
        }
        return get(builder.build().encode().toUri(), ObservationList.class);
    }

    private <T> T get(URI uri, Class<T> type) {
        return rest.get()
                .uri(uri)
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
