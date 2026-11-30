package com.argus.launch;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Launch 持久化。冻结后只读：不提供 update，任何变化都必须是新的 Launch。 */
@Repository
public class LaunchRepository {

    public record LaunchRow(
            String id,
            String name,
            String status,
            String qualityConclusion,
            String agentId,
            String agentVersion,
            String agentVersionId,
            String datasetName,
            String datasetVersion,
            String datasetId,
            String snapshotDigest,
            String environment,
            String manifestJson,
            String manifestDigest,
            String measurementDigest,
            String qualityPolicyDigest,
            String aggregationDigest,
            String idempotencyKey,
            String langfuseCiphertext,
            String langfuseNonce,
            String langfuseBaseUrl,
            String langfuseProjectId,
            OffsetDateTime createdAt) {
    }

    private final JdbcTemplate jdbc;

    public LaunchRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(LaunchRow row) {
        jdbc.update(
                """
                INSERT INTO experiment_launches
                  (id, name, status, quality_conclusion, agent_id, agent_version, agent_version_id,
                   dataset_name, dataset_version, dataset_id, snapshot_digest, environment,
                   manifest_json, manifest_digest, measurement_digest, quality_policy_digest,
                   aggregation_digest, idempotency_key,
                   langfuse_ciphertext, langfuse_nonce, langfuse_base_url, langfuse_project_id,
                   created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                row.id(),
                row.name(),
                row.status(),
                row.qualityConclusion(),
                row.agentId(),
                row.agentVersion(),
                row.agentVersionId(),
                row.datasetName(),
                row.datasetVersion(),
                row.datasetId(),
                row.snapshotDigest(),
                row.environment(),
                row.manifestJson(),
                row.manifestDigest(),
                row.measurementDigest(),
                row.qualityPolicyDigest(),
                row.aggregationDigest(),
                row.idempotencyKey(),
                row.langfuseCiphertext(),
                row.langfuseNonce(),
                row.langfuseBaseUrl(),
                row.langfuseProjectId(),
                row.createdAt());
    }

    public Optional<LaunchRow> findById(String id) {
        return jdbc.query("SELECT * FROM experiment_launches WHERE id = ?", this::map, id).stream().findFirst();
    }

    /** Langfuse Dataset Run 同步结果（无同步时为 empty）。 */
    public record LangfuseRun(String runId, String runPath, String syncMode, String experimentId) {
    }

    public Optional<LangfuseRun> langfuseRun(String launchId) {
        return jdbc.query(
                        "SELECT langfuse_run_id, langfuse_run_path, langfuse_sync_mode, "
                                + "langfuse_experiment_id FROM experiment_launches WHERE id = ?",
                        (rs, rowNum) -> new LangfuseRun(
                                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)),
                        launchId)
                .stream()
                .filter(run -> (run.runId() != null && !run.runId().isBlank())
                        || (run.experimentId() != null && !run.experimentId().isBlank())
                        || (run.syncMode() != null && !run.syncMode().isBlank()))
                .findFirst();
    }

    /** 记录同步结果；`runId` 仅 v3 有值，`experimentId` 是 v4 的实验身份。 */
    public int updateLangfuseRun(
            String launchId, String runId, String runPath, String syncMode, String experimentId) {
        return jdbc.update(
                "UPDATE experiment_launches SET langfuse_run_id = ?, langfuse_run_path = ?, "
                        + "langfuse_sync_mode = ?, langfuse_experiment_id = ? WHERE id = ?",
                runId,
                runPath,
                syncMode,
                experimentId,
                launchId);
    }

    public Optional<LaunchRow> findByIdempotencyKey(String key) {
        return jdbc
                .query("SELECT * FROM experiment_launches WHERE idempotency_key = ?", this::map, key)
                .stream()
                .findFirst();
    }

    /** 写入质量结论与判定明细。结论只由判定器给出，不在别处"顺手改成 PASS"。 */
    public int updateQuality(String launchId, String conclusion, String decisionJson) {
        return jdbc.update(
                "UPDATE experiment_launches SET quality_conclusion = ?, quality_decision_json = ? WHERE id = ?",
                conclusion,
                decisionJson,
                launchId);
    }

    public java.util.Optional<String> qualityDecisionOf(String launchId) {
        java.util.List<String> rows = jdbc.query(
                "SELECT quality_decision_json FROM experiment_launches WHERE id = ?",
                (rs, i) -> rs.getString(1),
                launchId);
        // 列可为 NULL；Optional.of(null) 会直接抛 NPE，这里必须显式判空。
        return rows.isEmpty() || rows.get(0) == null
                ? java.util.Optional.empty()
                : java.util.Optional.of(rows.get(0));
    }

    public List<LaunchRow> findAll() {
        return jdbc.query("SELECT * FROM experiment_launches ORDER BY created_at DESC", this::map);
    }

    private LaunchRow map(ResultSet rs, int rowNum) throws SQLException {
        return new LaunchRow(
                rs.getString("id"),
                rs.getString("name"),
                rs.getString("status"),
                rs.getString("quality_conclusion"),
                rs.getString("agent_id"),
                rs.getString("agent_version"),
                rs.getString("agent_version_id"),
                rs.getString("dataset_name"),
                rs.getString("dataset_version"),
                rs.getString("dataset_id"),
                rs.getString("snapshot_digest"),
                rs.getString("environment"),
                rs.getString("manifest_json"),
                rs.getString("manifest_digest"),
                rs.getString("measurement_digest"),
                rs.getString("quality_policy_digest"),
                rs.getString("aggregation_digest"),
                rs.getString("idempotency_key"),
                rs.getString("langfuse_ciphertext"),
                rs.getString("langfuse_nonce"),
                rs.getString("langfuse_base_url"),
                rs.getString("langfuse_project_id"),
                rs.getObject("created_at", OffsetDateTime.class));
    }
}
