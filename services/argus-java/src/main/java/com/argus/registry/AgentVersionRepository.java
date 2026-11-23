package com.argus.registry;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * AgentVersion 表。
 *
 * <p>版本不可变：写入后不提供 update 方法。摘要不同却复用同一版本号时，
 * 由服务层拒绝（409），而不是覆盖历史——覆盖会让已封存的 Manifest 失去意义。
 */
@Repository
public class AgentVersionRepository {

    public record VersionRow(
            String id,
            String agentId,
            String version,
            String specJson,
            String specDigest,
            String endpoint,
            String environment,
            String credentialId,
            OffsetDateTime createdAt) {
    }

    private final JdbcTemplate jdbc;

    public AgentVersionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(VersionRow row) {
        jdbc.update(
                """
                INSERT INTO agent_versions
                  (id, agent_id, version, spec_json, spec_digest, endpoint, environment, credential_id, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                row.id(),
                row.agentId(),
                row.version(),
                row.specJson(),
                row.specDigest(),
                row.endpoint(),
                row.environment(),
                row.credentialId(),
                row.createdAt());
    }

    public Optional<VersionRow> findByAgentAndVersion(String agentId, String version) {
        return jdbc
                .query(
                        "SELECT * FROM agent_versions WHERE agent_id = ? AND version = ?",
                        this::map,
                        agentId,
                        version)
                .stream()
                .findFirst();
    }

    public Optional<VersionRow> findById(String id) {
        return jdbc.query("SELECT * FROM agent_versions WHERE id = ?", this::map, id).stream().findFirst();
    }

    public List<VersionRow> findByAgent(String agentId) {
        return jdbc.query(
                "SELECT * FROM agent_versions WHERE agent_id = ? ORDER BY created_at DESC", this::map, agentId);
    }

    /** 统计引用某凭据的版本数：删除凭据前必须为 0，否则历史版本会失去可解释性。 */
    public int countByCredentialId(String credentialId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(1) FROM agent_versions WHERE credential_id = ?", Integer.class, credentialId);
        return count == null ? 0 : count;
    }

    public int countByAgent(String agentId) {
        Integer count =
                jdbc.queryForObject("SELECT COUNT(1) FROM agent_versions WHERE agent_id = ?", Integer.class, agentId);
        return count == null ? 0 : count;
    }

    private VersionRow map(ResultSet rs, int rowNum) throws SQLException {
        return new VersionRow(
                rs.getString("id"),
                rs.getString("agent_id"),
                rs.getString("version"),
                rs.getString("spec_json"),
                rs.getString("spec_digest"),
                rs.getString("endpoint"),
                rs.getString("environment"),
                rs.getString("credential_id"),
                rs.getObject("created_at", OffsetDateTime.class));
    }
}
