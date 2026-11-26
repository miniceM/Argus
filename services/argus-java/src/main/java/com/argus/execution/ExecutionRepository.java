package com.argus.execution;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 执行状态的持久化、租约队列与状态迁移。
 *
 * <p>所有状态变更都用**条件更新**（`WHERE status = ?` / `WHERE lease_token = ?`），
 * 而不是"先读后写"：多 worker、多实例、取消并发时，只有真正把行从旧状态改成新状态的那一次算成功。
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
            String leaseToken,
            OffsetDateTime leaseExpiresAt,
            String workerId,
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

    /** FROZEN → QUEUED：只有一次能成功；真正进入 RUNNING 由 worker 首次抢占时完成。 */
    public int tryEnqueue(String launchId) {
        return jdbc.update(
                "UPDATE experiment_launches SET status = 'QUEUED' WHERE id = ? AND status = 'FROZEN'", launchId);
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

    /** QUEUED → RUNNING：第一个 worker 抢到任务时置位，重复调用无副作用。 */
    public int markRunning(String launchId) {
        return jdbc.update(
                "UPDATE experiment_launches SET status = 'RUNNING' WHERE id = ? AND status = 'QUEUED'", launchId);
    }

    /**
     * 取消：未开始的直接置 CANCELLED；执行中的转 CANCELLING 并把代际 +1，
     * 使所有已在飞行的任务在写入前被判定为过期。
     */
    public int requestCancel(String launchId) {
        int untouched = jdbc.update(
                "UPDATE experiment_launches SET status = 'CANCELLED', generation = generation + 1 "
                        + "WHERE id = ? AND status IN ('FROZEN', 'QUEUED')",
                launchId);
        if (untouched > 0) {
            return untouched;
        }
        return jdbc.update(
                "UPDATE experiment_launches SET status = 'CANCELLING', generation = generation + 1 "
                        + "WHERE id = ? AND status = 'RUNNING'",
                launchId);
    }

    public int finish(String launchId, String status) {
        return jdbc.update(
                "UPDATE experiment_launches SET status = ? "
                        + "WHERE id = ? AND status IN ('QUEUED', 'RUNNING', 'CANCELLING')",
                status,
                launchId);
    }

    /** 取消时把还没被抢走的条目直接置为 cancelled：它们不该再被任何 worker 领走。 */
    public int cancelPendingItems(String launchId) {
        return jdbc.update(
                """
                UPDATE execution_items
                   SET status = 'cancelled', finished_at = now(), lease_token = NULL, lease_expires_at = NULL
                 WHERE launch_id = ? AND status = 'pending'
                """,
                launchId);
    }

    public void deleteItems(String launchId) {
        jdbc.update(
                "DELETE FROM execution_attempts WHERE item_id IN (SELECT id FROM execution_items WHERE launch_id = ?)",
                launchId);
        jdbc.update("DELETE FROM execution_items WHERE launch_id = ?", launchId);
    }

    /**
     * 终态 Launch → QUEUED，并递增代际、清空旧结论。
     *
     * <p>递增代际的理由与取消一致：任何上一轮迟到的写回都必须被判为过期，
     * 不能把旧结果混进这一轮。只允许从终态进入，避免"跑到一半再来一次"。
     */
    public int requeueLaunch(String launchId) {
        return jdbc.update(
                """
                UPDATE experiment_launches
                   SET status = 'QUEUED', generation = generation + 1,
                       quality_conclusion = 'unknown', quality_decision_json = NULL
                 WHERE id = ? AND status IN ('COMPLETED', 'FAILED', 'PARTIAL_FAILED')
                """,
                launchId);
    }

    /**
     * 把失败项重置为 pending，成功条目原样保留。
     *
     * <p>同时删除这些条目旧的 Attempt：不删会让新尝试的 {@code attempt_no} 与历史冲突，
     * 审计时也分不清"上一轮的失败"和"这一轮的重试"。
     */
    public int requeueFailedItems(String launchId) {
        jdbc.update(
                """
                DELETE FROM execution_attempts
                 WHERE item_id IN (SELECT id FROM execution_items
                                    WHERE launch_id = ? AND status IN ('failed', 'timed_out'))
                """,
                launchId);
        return jdbc.update(
                """
                UPDATE execution_items
                   SET status = 'pending', attempt_count = 0, error_code = NULL, error_message = NULL,
                       output_json = NULL, trace_id = NULL, duration_ms = NULL,
                       worker_id = NULL, lease_token = NULL, lease_expires_at = NULL,
                       started_at = NULL, finished_at = NULL
                 WHERE launch_id = ? AND status IN ('failed', 'timed_out')
                """,
                launchId);
    }

    /**
     * CANCELLED → QUEUED：用户要"接着跑"被取消的那一轮。
     *
     * <p>与 {@link #requeueLaunch(String)} 的区别只在起点：这里是取消后的恢复，不是终态重跑。
     * 同样递增代际——取消时那一代在飞的请求不能把结果写进这一轮。
     */
    public int resumeLaunch(String launchId) {
        return jdbc.update(
                """
                UPDATE experiment_launches
                   SET status = 'QUEUED', generation = generation + 1,
                       quality_conclusion = 'unknown', quality_decision_json = NULL
                 WHERE id = ? AND status = 'CANCELLED'
                """,
                launchId);
    }

    /** CANCELLED → FROZEN：还没有任何执行条目（冻结后直接取消），恢复到"可执行"而不是"排队"。 */
    public int restoreToFrozen(String launchId) {
        return jdbc.update(
                """
                UPDATE experiment_launches
                   SET status = 'FROZEN', generation = generation + 1,
                       quality_conclusion = 'unknown', quality_decision_json = NULL
                 WHERE id = ? AND status = 'CANCELLED'
                """,
                launchId);
    }

    /** 把取消的条目重置为 pending：成功条目与它们的评分保留，只补跑没跑完的部分。 */
    public int requeueCancelledItems(String launchId) {
        jdbc.update(
                """
                DELETE FROM execution_attempts
                 WHERE item_id IN (SELECT id FROM execution_items
                                    WHERE launch_id = ? AND status = 'cancelled')
                """,
                launchId);
        return jdbc.update(
                """
                UPDATE execution_items
                   SET status = 'pending', attempt_count = 0, error_code = NULL, error_message = NULL,
                       output_json = NULL, trace_id = NULL, duration_ms = NULL,
                       worker_id = NULL, lease_token = NULL, lease_expires_at = NULL,
                       started_at = NULL, finished_at = NULL
                 WHERE launch_id = ? AND status = 'cancelled'
                """,
                launchId);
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

    // ---- 租约队列 ----

    /**
     * 抢占待执行项：先选候选，再用条件更新逐条抢占。
     *
     * <p>条件更新是唯一仲裁：多个 worker（或多实例）同时抢同一条，只有把
     * `status='pending'` 改成 `running` 的那一次会成功。
     */
    public List<ItemRow> claim(String workerId, int limit, int leaseSeconds) {
        List<String> candidates = jdbc.query(
                "SELECT id FROM execution_items WHERE status = 'pending' ORDER BY dataset_item_id LIMIT ?",
                (rs, i) -> rs.getString(1),
                limit);
        List<ItemRow> claimed = new ArrayList<>();
        // 过期时间在 Java 侧计算：H2 不支持 `? * INTERVAL '1' SECOND`，
        // 而表达式改动会让 PG/H2 出现两套 SQL，得不偿失。
        java.time.OffsetDateTime expiresAt =
                java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC).plusSeconds(leaseSeconds);
        for (String id : candidates) {
            String token = UUID.randomUUID().toString();
            int rows = jdbc.update(
                    """
                    UPDATE execution_items
                       SET status = 'running', lease_token = ?, worker_id = ?,
                           lease_expires_at = ?,
                           started_at = COALESCE(started_at, now())
                     WHERE id = ? AND status = 'pending'
                    """,
                    token,
                    workerId,
                    expiresAt,
                    id);
            if (rows == 1) {
                claimed.add(findItem(id).orElseThrow());
            }
        }
        return claimed;
    }

    /** 租约过期的 running 项回到 pending：崩溃 worker 的任务由此被接管。 */
    public int recoverExpired() {
        return jdbc.update(
                """
                UPDATE execution_items
                   SET status = 'pending', lease_token = NULL, lease_expires_at = NULL, worker_id = NULL
                 WHERE status = 'running' AND lease_expires_at IS NOT NULL AND lease_expires_at < now()
                """);
    }

    public Optional<ItemRow> findItem(String id) {
        return jdbc.query("SELECT * FROM execution_items WHERE id = ?", this::mapItem, id).stream().findFirst();
    }

    /** 只有持有当前租约的 worker 才能写回结果；过期 worker 的迟到写入被丢弃。 */
    public int finishItemGuarded(
            String itemId,
            String leaseToken,
            String status,
            int attemptCount,
            String errorCode,
            String errorMessage,
            String outputJson,
            String traceId,
            Integer durationMs) {
        return jdbc.update(
                """
                UPDATE execution_items
                   SET status = ?, attempt_count = ?, error_code = ?, error_message = ?,
                       output_json = ?, trace_id = ?, duration_ms = ?, finished_at = now(),
                       lease_token = NULL, lease_expires_at = NULL
                 WHERE id = ? AND lease_token = ?
                """,
                status, attemptCount, errorCode, errorMessage, outputJson, traceId, durationMs,
                itemId, leaseToken);
    }

    public int pendingCount(String launchId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(1) FROM execution_items WHERE launch_id = ? AND status IN ('pending','running')",
                Integer.class,
                launchId);
        return count == null ? 0 : count;
    }

    /**
     * 处于执行态、需要被收口的 Launch。
     *
     * <p>不能写成"join 未终态条目"：最后一条刚跑完时集合会变空，Launch 就永远停在 RUNNING。
     * 收口条件应由调用方用 {@link #pendingCount(String)} 判断。
     */
    public List<String> launchesInProgress() {
        return jdbc.queryForList(
                "SELECT id FROM experiment_launches WHERE status IN ('QUEUED','RUNNING','CANCELLING')",
                String.class);
    }

    public List<ItemRow> itemsOf(String launchId) {
        return jdbc.query(
                "SELECT * FROM execution_items WHERE launch_id = ? ORDER BY dataset_item_id", this::mapItem, launchId);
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
                rs.getString("lease_token"),
                rs.getObject("lease_expires_at", OffsetDateTime.class),
                rs.getString("worker_id"),
                rs.getObject("started_at", OffsetDateTime.class),
                rs.getObject("finished_at", OffsetDateTime.class));
    }
}
