package com.argus.web;

import com.argus.common.ApiException;
import com.argus.launch.DatasetSnapshotRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 不可变数据集快照的读取。
 *
 * <p>给"这一轮到底测了哪些题"提供独立证据：不依赖 Langfuse 上数据集当前的样子，
 * 也不依赖原始 Manifest 是否还留着。
 */
@RestController
@RequestMapping("/api/v1/dataset-snapshots")
public class DatasetSnapshotController {

    private final DatasetSnapshotRepository snapshots;
    private final ObjectMapper mapper;

    public DatasetSnapshotController(DatasetSnapshotRepository snapshots, ObjectMapper mapper) {
        this.snapshots = snapshots;
        this.mapper = mapper;
    }

    @GetMapping("/{digest}")
    public Map<String, Object> get(@PathVariable String digest) {
        DatasetSnapshotRepository.SnapshotRow row = snapshots
                .findByDigest(digest)
                .orElseThrow(() -> ApiException.notFound("SNAPSHOT_NOT_FOUND", "快照不存在: " + digest));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("snapshot_digest", row.digest());
        body.put("dataset_name", row.datasetName());
        body.put("dataset_id", row.datasetId());
        body.put("dataset_version", row.datasetVersion());
        body.put("item_count", row.itemCount());
        body.put("dataset", readJson(row.datasetJson()));
        body.put("created_at", row.createdAt());
        return body;
    }

    private Object readJson(String json) {
        try {
            return mapper.readValue(json, Object.class);
        } catch (Exception e) {
            // 快照内容损坏不应让接口 500：原样返回字符串，至少可人工排查。
            return json;
        }
    }
}
