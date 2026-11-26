package com.argus.execution;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 发布门禁判定记录。结论与理由一起落库，便于审计"为什么放行/拦截"。 */
@Repository
public class ReleaseGateRepository {

    public record GateRow(
            String id,
            String agentId,
            String environment,
            String candidateLaunchId,
            String baselineLaunchId,
            String snapshotDigest,
            String decision,
            String reasonsJson,
            OffsetDateTime createdAt) {
    }

    private final JdbcTemplate jdbc;

    public ReleaseGateRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(GateRow row) {
        jdbc.update(
                """
                INSERT INTO release_gates
                  (id, agent_id, environment, candidate_launch_id, baseline_launch_id,
                   snapshot_digest, decision, reasons_json, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                row.id(), row.agentId(), row.environment(), row.candidateLaunchId(),
                row.baselineLaunchId(), row.snapshotDigest(), row.decision(), row.reasonsJson(),
                row.createdAt());
    }

    public Optional<GateRow> findById(String id) {
        return jdbc.query("SELECT * FROM release_gates WHERE id = ?", this::map, id).stream().findFirst();
    }

    /** 按 Agent + 环境倒序列出最近判定；两个条件都可选。 */
    public List<GateRow> list(String agentId, String environment, int limit) {
        StringBuilder sql = new StringBuilder("SELECT * FROM release_gates WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        if (agentId != null && !agentId.isBlank()) {
            sql.append(" AND agent_id = ?");
            args.add(agentId);
        }
        if (environment != null && !environment.isBlank()) {
            sql.append(" AND environment = ?");
            args.add(environment);
        }
        sql.append(" ORDER BY created_at DESC LIMIT ?");
        args.add(Math.max(1, Math.min(limit, 200)));
        return jdbc.query(sql.toString(), this::map, args.toArray());
    }

    private GateRow map(ResultSet rs, int rowNum) throws SQLException {
        return new GateRow(
                rs.getString("id"),
                rs.getString("agent_id"),
                rs.getString("environment"),
                rs.getString("candidate_launch_id"),
                rs.getString("baseline_launch_id"),
                rs.getString("snapshot_digest"),
                rs.getString("decision"),
                rs.getString("reasons_json"),
                rs.getObject("created_at", OffsetDateTime.class));
    }
}
