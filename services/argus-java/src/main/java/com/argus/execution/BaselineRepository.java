package com.argus.execution;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 基线绑定：Agent + 环境 → 一个 Launch。
 *
 * <p>只存引用，不存结论：基线的"质量"永远由那个 Launch 当时冻结的证据决定，
 * 复制一份到这里只会制造两份会漂移的真相。
 */
@Repository
public class BaselineRepository {

    public record BaselineRow(String agentId, String environment, String launchId, OffsetDateTime updatedAt) {
    }

    private final JdbcTemplate jdbc;

    public BaselineRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<BaselineRow> find(String agentId, String environment) {
        return jdbc.query(
                        "SELECT * FROM agent_baselines WHERE agent_id = ? AND environment = ?",
                        this::map,
                        agentId,
                        environment)
                .stream()
                .findFirst();
    }

    public List<BaselineRow> list(String environment) {
        return jdbc.query(
                "SELECT * FROM agent_baselines WHERE environment = ? ORDER BY agent_id",
                this::map,
                environment);
    }

    /** 覆盖写：同一 Agent + 环境只保留最后一次设定。 */
    public void upsert(String agentId, String environment, String launchId) {
        int updated = jdbc.update(
                "UPDATE agent_baselines SET launch_id = ?, updated_at = ? WHERE agent_id = ? AND environment = ?",
                launchId,
                OffsetDateTime.now(java.time.ZoneOffset.UTC),
                agentId,
                environment);
        if (updated == 0) {
            jdbc.update(
                    "INSERT INTO agent_baselines (agent_id, environment, launch_id, updated_at) VALUES (?, ?, ?, ?)",
                    agentId,
                    environment,
                    launchId,
                    OffsetDateTime.now(java.time.ZoneOffset.UTC));
        }
    }

    public int delete(String agentId, String environment) {
        return jdbc.update(
                "DELETE FROM agent_baselines WHERE agent_id = ? AND environment = ?", agentId, environment);
    }

    private BaselineRow map(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new BaselineRow(
                rs.getString("agent_id"),
                rs.getString("environment"),
                rs.getString("launch_id"),
                rs.getObject("updated_at", OffsetDateTime.class));
    }
}
