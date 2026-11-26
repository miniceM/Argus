package com.argus.execution;

import com.argus.evaluation.TypedEvaluationResult;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 类型化评测结果的持久化。
 *
 * <p>值按类型分列存放而不是统一塞进 JSON：布尔 `false`、数值 `0`、文本缺失是三种不同的事实，
 * 混存会让下游"缺证据"与"明确不通过"再也分不开。
 */
@Repository
public class EvaluationRepository {

    public record ResultRow(
            String id,
            String launchId,
            String datasetItemId,
            String evaluatorId,
            String valueType,
            Double numericValue,
            String textValue,
            Boolean booleanValue,
            String comment,
            String bindingId,
            OffsetDateTime createdAt) {

        public TypedEvaluationResult toTyped() {
            return switch (valueType) {
                case TypedEvaluationResult.NUMERIC -> TypedEvaluationResult.numeric(evaluatorId, numericValue, comment);
                case TypedEvaluationResult.BOOLEAN -> TypedEvaluationResult.bool(evaluatorId, Boolean.TRUE.equals(booleanValue), comment);
                case TypedEvaluationResult.CATEGORICAL -> TypedEvaluationResult.categorical(evaluatorId, textValue, comment);
                default -> TypedEvaluationResult.text(evaluatorId, textValue, comment);
            };
        }
    }

    private final JdbcTemplate jdbc;

    public EvaluationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(
            String launchId, String datasetItemId, String evaluatorId, String bindingId, TypedEvaluationResult result) {
        Double numeric = null;
        String text = null;
        Boolean bool = null;
        switch (result.dataType()) {
            case TypedEvaluationResult.NUMERIC -> numeric = ((Number) result.value()).doubleValue();
            case TypedEvaluationResult.BOOLEAN -> bool = (Boolean) result.value();
            default -> text = String.valueOf(result.value());
        }
        jdbc.update(
                """
                INSERT INTO evaluation_results
                  (id, launch_id, dataset_item_id, evaluator_id, value_type, numeric_value, text_value,
                   boolean_value, comment, binding_id, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                UUID.randomUUID().toString(),
                launchId,
                datasetItemId,
                evaluatorId,
                result.dataType(),
                numeric,
                text,
                bool,
                truncate(result.comment(), 1900),
                bindingId,
                OffsetDateTime.now(ZoneOffset.UTC));
    }

    public List<ResultRow> listByLaunch(String launchId) {
        return jdbc.query(
                "SELECT * FROM evaluation_results WHERE launch_id = ? ORDER BY dataset_item_id, evaluator_id",
                this::map,
                launchId);
    }

    /** 按 item 分组的结果，供判定与展示。 */
    public Map<String, List<ResultRow>> byItem(String launchId) {
        Map<String, List<ResultRow>> grouped = new LinkedHashMap<>();
        for (ResultRow row : listByLaunch(launchId)) {
            grouped.computeIfAbsent(row.datasetItemId(), key -> new java.util.ArrayList<>()).add(row);
        }
        return grouped;
    }

    public int countByLaunch(String launchId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(1) FROM evaluation_results WHERE launch_id = ?", Integer.class, launchId);
        return count == null ? 0 : count;
    }

    /**
     * 清理失败条目的旧评分：重跑失败项时，旧评分对应的是旧输出，
     * 留着会让结论与证据不同源（新执行结果 + 旧评分）。
     */
    public int deleteForFailedItems(String launchId) {
        return jdbc.update(
                """
                DELETE FROM evaluation_results
                 WHERE launch_id = ?
                   AND dataset_item_id IN (SELECT dataset_item_id FROM execution_items
                                            WHERE launch_id = ? AND status IN ('failed', 'timed_out'))
                """,
                launchId,
                launchId);
    }

    /** 清理被取消条目的旧评分：恢复后这些条目会重新执行，旧评分不能留着冒充新证据。 */
    public int deleteForCancelledItems(String launchId) {
        return jdbc.update(
                """
                DELETE FROM evaluation_results
                 WHERE launch_id = ?
                   AND dataset_item_id IN (SELECT dataset_item_id FROM execution_items
                                            WHERE launch_id = ? AND status = 'cancelled')
                """,
                launchId,
                launchId);
    }

    /**
     * 清空整轮评分：重评（不重调）前必须调用。
     *
     * <p>`evaluation_results` 上有 `(launch_id, dataset_item_id, evaluator_id)` 唯一约束，
     * 不删旧行直接重评会撞约束；而"覆盖"又会让值类型/注释残留旧值。先删后插最干净，
     * 且与调用方处于同一事务，失败会整体回滚、旧证据不丢。
     */
    public int deleteByLaunch(String launchId) {
        return jdbc.update("DELETE FROM evaluation_results WHERE launch_id = ?", launchId);
    }

    private ResultRow map(ResultSet rs, int rowNum) throws SQLException {
        return new ResultRow(
                rs.getString("id"),
                rs.getString("launch_id"),
                rs.getString("dataset_item_id"),
                rs.getString("evaluator_id"),
                rs.getString("value_type"),
                (Double) rs.getObject("numeric_value"),
                rs.getString("text_value"),
                (Boolean) rs.getObject("boolean_value"),
                rs.getString("comment"),
                rs.getString("binding_id"),
                rs.getObject("created_at", OffsetDateTime.class));
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
