package com.argus.launch;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 不可变数据集快照修订。
 *
 * <p>为什么单独存：`experiment_launches.snapshot_digest` 只是引用，回答不了
 * "这个 digest 具体包含哪些条目"。Langfuse 上的数据集会被编辑，评测证据必须能自证——
 * 否则事后无法判断"回归"是 Agent 变了，还是题目被改了。
 *
 * <p>同一 digest 只存一份：内容由 digest 保证一致，重复创建 Launch 不会堆行；
 * 重复登记不覆盖首次记录，保留"这份数据第一次被用到"的时间。
 */
@Repository
public class DatasetSnapshotRepository {

    public record SnapshotRow(
            String digest,
            String datasetName,
            String datasetId,
            String datasetVersion,
            int itemCount,
            String datasetJson,
            OffsetDateTime createdAt) {
    }

    private final JdbcTemplate jdbc;

    public DatasetSnapshotRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 幂等登记：已有同 digest 直接返回，不覆盖。 */
    public void recordIfAbsent(SnapshotRow row) {
        Integer exists = jdbc.queryForObject(
                "SELECT COUNT(1) FROM dataset_snapshots WHERE snapshot_digest = ?", Integer.class, row.digest());
        if (exists != null && exists > 0) {
            return;
        }
        try {
            jdbc.update(
                    """
                    INSERT INTO dataset_snapshots
                      (snapshot_digest, dataset_name, dataset_id, dataset_version, item_count, dataset_json, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """,
                    row.digest(), row.datasetName(), row.datasetId(), row.datasetVersion(),
                    row.itemCount(), row.datasetJson(), row.createdAt());
        } catch (DuplicateKeyException race) {
            // 并发同 digest：以先写入者为准，内容相同，无需重试。
        }
    }

    public Optional<SnapshotRow> findByDigest(String digest) {
        return jdbc.query("SELECT * FROM dataset_snapshots WHERE snapshot_digest = ?", this::map, digest)
                .stream()
                .findFirst();
    }

    public int count() {
        Integer value = jdbc.queryForObject("SELECT COUNT(1) FROM dataset_snapshots", Integer.class);
        return value == null ? 0 : value;
    }

    private SnapshotRow map(ResultSet rs, int rowNum) throws SQLException {
        return new SnapshotRow(
                rs.getString("snapshot_digest"),
                rs.getString("dataset_name"),
                rs.getString("dataset_id"),
                rs.getString("dataset_version"),
                rs.getInt("item_count"),
                rs.getString("dataset_json"),
                rs.getObject("created_at", OffsetDateTime.class));
    }
}
