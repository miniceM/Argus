package com.argus.bridge.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/** trace 下的观测摘要列表。 */
public record ObservationList(
        @JsonProperty("count") int count,
        @JsonProperty("observations") List<ObservationRow> observations) {
}
