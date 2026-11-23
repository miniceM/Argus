package com.argus.bridge.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/** 某一 environment 下的候选列表。 */
public record CandidateList(
        @JsonProperty("environment") String environment,
        @JsonProperty("count") int count,
        @JsonProperty("candidates") List<ScoreCandidate> candidates) {
}
