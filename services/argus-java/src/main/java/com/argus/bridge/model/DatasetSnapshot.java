package com.argus.bridge.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/** 已冻结的数据集快照；snapshotDigest 由桥接层按条目 id 排序后计算。 */
public record DatasetSnapshot(
        @JsonProperty("dataset_name") String datasetName,
        @JsonProperty("dataset_id") String datasetId,
        @JsonProperty("dataset_version") String datasetVersion,
        @JsonProperty("snapshot_digest") String snapshotDigest,
        @JsonProperty("items_count") int itemsCount,
        @JsonProperty("items") List<DatasetItem> items) {
}
