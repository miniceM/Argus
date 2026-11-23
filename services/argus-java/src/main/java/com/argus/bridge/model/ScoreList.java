package com.argus.bridge.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/** Score 查询结果。 */
public record ScoreList(
        @JsonProperty("count") int count,
        @JsonProperty("scores") List<ScoreRow> scores) {
}
