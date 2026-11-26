package com.argus.bridge.model;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Bridge 写入 Langfuse 运行/实验的结果。 */
public record DatasetRunSync(
        @JsonProperty("accepted") boolean accepted,
        @JsonProperty("sync_mode") String syncMode,
        @JsonProperty("unsupported_reason") String unsupportedReason,
        @JsonProperty("run_name") String runName,
        @JsonProperty("run_id") String runId,
        @JsonProperty("experiment_id") String experimentId,
        @JsonProperty("experiment_visible") Boolean experimentVisible,
        @JsonProperty("dataset_id") String datasetId,
        @JsonProperty("run_url_path") String runUrlPath,
        @JsonProperty("traces") int traces,
        @JsonProperty("scores_written") int scoresWritten,
        @JsonProperty("scores_skipped") int scoresSkipped,
        @JsonProperty("items_linked") int itemsLinked,
        @JsonProperty("items_skipped") int itemsSkipped,
        @JsonProperty("items_failed") int itemsFailed) {
}
