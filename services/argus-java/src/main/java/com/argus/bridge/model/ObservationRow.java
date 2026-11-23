package com.argus.bridge.model;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 观测摘要；桥接层刻意不返回 input/output。 */
public record ObservationRow(
        @JsonProperty("observation_id") String observationId,
        @JsonProperty("trace_id") String traceId,
        @JsonProperty("name") String name,
        @JsonProperty("type") String type,
        @JsonProperty("parent_observation_id") String parentObservationId,
        @JsonProperty("start_time") String startTime,
        @JsonProperty("end_time") String endTime,
        @JsonProperty("level") String level,
        @JsonProperty("environment") String environment) {
}
