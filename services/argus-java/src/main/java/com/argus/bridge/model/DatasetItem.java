package com.argus.bridge.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * 数据集条目。input / expectedOutput / metadata 保持为不透明 JSON：
 * Java 侧只负责冻结与传递，不解释业务字段结构。
 */
public record DatasetItem(
        @JsonProperty("id") String id,
        @JsonProperty("input") JsonNode input,
        @JsonProperty("expected_output") JsonNode expectedOutput,
        @JsonProperty("metadata") JsonNode metadata) {
}
