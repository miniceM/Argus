package com.argus.execution;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 执行状态的持久化与状态迁移。
 *
 * <p>所有状态变更都用**条件更新**（`WHERE status = ?`），而不是"先读后写"：
 * 多实例/重试/取消并发时，只有真正把行从旧状态改成新状态的那一次算成功。
 * 这是 Python 侧 CAS 语义在 SQL 层的等价实现。
 */
@Repository
public class ExecutionRepository {

    public record ItemRow(
            String id,
            String launchId,
            String datasetItemId,
            String status,
            int attemptCount,
            String errorCode,
            String errorMessage,
            String outputJson,
            String traceId,
            Integer durationMs,
            OffsetDateTime startedAt,
            OffsetDateTime finishedAt) {
    }

    public record AttemptRow(
            String id,
            String itemId,
            int attemptNo,
            String status,
            Integer httpStatus,
            String errorCode,
            Integer durationMs,
            String traceparent,
            OffsetDateTime startedAt,
            OffsetDateTime finishedAt) {
    }

    private final JdbcTemplate jdbc;

    public ExecutionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** FROZEN → RUNNING：只有一次能成功，重复执行请求会拿到 0。 */
    public int tryStart(String launchId) {
        return jdbc.update(
                "UPDATE experiment_launches SET status = 'RUNNING' WHERE id = ? AND status = 'FROZEN'", launchId);
    }

    public Optional<String> statusOf(String launchId) {
        return jdbc
                .query("SELECT status FROM experiment_launches WHERE id = ?", (rs, i) -> rs.getString(1), launchId)
                .stream()
                .findFirst();
    }

    public Optional<Integer> generationOf(String launchId) {
        return jdbc
                .query("SELECT generation FROM experiment_launches WHERE id = ?", (rs, i) -> rs.getInt(1), launchId)
                .stream()
                .findFirst();
    }

    /**
     * 取消：未开始的直接置 CANCELLED；执行中的转 CANCELLING 并把代际 +1，
     * 使所有已在飞行的任务在写入前被判定为过期。
     */
    public int requestCancel(String launchId) {
        int frozen = jdbc.update(
                "UPDATE experiment_launches SET status = 'CANCELLED', generation = generation + 1 "
                        + "WHERE id = ? AND status = 'FROZEN'",
                launchId);
        if (frozen > 0) {
            return frozen;
        }
        return jdbc.update(
                "UPDATE experiment_launches SET status = 'CANCELLING', generation = generation + 1 "
                        + "WHERE id = ? AND status = 'RUNNING'",
                launchId);
    }

    public int finish(String launchId, String status) {
        return jdbc.update(
                "UPDATE experiment_launches SET status = ? WHERE id = ? AND status IN ('RUNNING', 'CANCELLING')",
                status,
                launchId);
    }

    public void deleteItems(String launchId) {
        jdbc.update("DELETE FROM execution_attempts WHERE item_id IN (SELECT id FROM execution_items WHERE launch_id = ?)", launchId);
        jdbc.update("DELETE FROM execution_items WHERE launch_id = ?", launchId);
    }

    public void insertItem(ItemRow row) {
        jdbc.update(
                """
                INSERT INTO execution_items
                  (id, launch_id, dataset_item_id, status, attempt_count, started_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                row.id(), row.launchId(), row.datasetItemId(), row.status(), row.attemptCount(), row.startedAt());
    }

    public int markItemRunning(String itemId) {
        return jdbc.update(
                "UPDATE execution_items SET status = 'running', started_at = now() WHERE id = ? AND status = 'pending'",
                itemId);
    }

    public int markItemCancelled(String itemId) {
        return jdbc.update(
                "UPDATE execution_items SET status = 'cancelled', finished_at = now() WHERE id = ? AND status IN ('pending','running')",
                itemId);
    }

    public void insertAttempt(AttemptRow row) {
        jdbc.update(
                """
                INSERT INTO execution_attempts
                  (id, item_id, attempt_no, status, http_status, error_code, duration_ms, traceparent,
                   started_at, finished_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                row.id(), row.itemId(), row.attemptNo(), row.status(), row.httpStatus(), row.errorCode(),
                row.durationMs(), row.traceparent(), row.startedAt(), row.finishedAt());
    }

    public void finishItem(
            String itemId,
            String status,
            int attemptCount,
            String errorCode,
            String errorMessage,
            String outputJson,
            String traceId,
            Integer durationMs) {
        jdbc.update(
                """
                UPDATE execution_items
                   SET status = ?, attempt_count = ?, error_code = ?, error_message = ?,
                       output_json = ?, trace_id = ?, duration_ms = ?, finished_at = now()
                 WHERE id = ?
                """,
                status, attemptCount, errorCode, errorMessage, outputJson, traceId, durationMs, itemId);
    }

    public List<ItemRow> itemsOf(String launchId) {
        return jdbc.query("SELECT * FROM execution_items WHERE launch_id = ? ORDER BY dataset_item_id", this::mapItem, launchId);
    }

    public int countByStatus(String launchId, String status) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(1) FROM execution_items WHERE launch_id = ? AND status = ?",
                Integer.class,
                launchId,
                status);
        return count == null ? 0 : count;
    }

    private ItemRow mapItem(ResultSet rs, int rowNum) throws SQLException {
        return new ItemRow(
                rs.getString("id"),
                rs.getString("launch_id"),
                rs.getString("dataset_item_id"),
                rs.getString("status"),
                rs.getInt("attempt_count"),
                rs.getString("error_code"),
                rs.getString("error_message"),
                rs.getString("output_json"),
                rs.getString("trace_id"),
                (Integer) rs.getObject("duration_ms"),
                rs.getObject("started_at", OffsetDateTime.class),
                rs.getObject("finished_at", OffsetDateTime.class));
    }
}
