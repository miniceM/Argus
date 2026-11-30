package com.argus.registry;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Agent 主表。 */
@Repository
public class AgentRepository {

    /**
     * 行结构。
     *
     * <p>`langfuse*` 四列是 Agent 级 Langfuse 绑定：pk/sk 只以密文形式存在，
     * base_url / project_id 是标识（非密钥），用于拼深链与前端展示。
     */
    public record AgentRow(
            String id,
            String name,
            String description,
            String status,
            OffsetDateTime createdAt,
            String langfuseCiphertext,
            String langfuseNonce,
            String langfuseBaseUrl,
            String langfuseProjectId) {

        public boolean langfuseBound() {
            return langfuseCiphertext != null
                    && !langfuseCiphertext.isBlank()
                    && langfuseNonce != null
                    && !langfuseNonce.isBlank();
        }
    }

    private final JdbcTemplate jdbc;

    public AgentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(AgentRow row) {
        jdbc.update(
                "INSERT INTO agents (id, name, description, status, created_at,"
                        + " langfuse_ciphertext, langfuse_nonce, langfuse_base_url, langfuse_project_id)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                row.id(),
                row.name(),
                row.description(),
                row.status(),
                row.createdAt(),
                row.langfuseCiphertext(),
                row.langfuseNonce(),
                row.langfuseBaseUrl(),
                row.langfuseProjectId());
    }

    /** 绑定/换绑 Langfuse。只动这四列，不影响 Agent 的其它属性。 */
    public int updateLangfuse(
            String agentId, String ciphertext, String nonce, String baseUrl, String projectId) {
        return jdbc.update(
                "UPDATE agents SET langfuse_ciphertext = ?, langfuse_nonce = ?,"
                        + " langfuse_base_url = ?, langfuse_project_id = ? WHERE id = ?",
                ciphertext,
                nonce,
                baseUrl,
                projectId,
                agentId);
    }

    public Optional<AgentRow> findById(String id) {
        return jdbc.query("SELECT * FROM agents WHERE id = ?", this::map, id).stream().findFirst();
    }

    public List<AgentRow> findAll() {
        return jdbc.query("SELECT * FROM agents ORDER BY created_at DESC", this::map);
    }

    public boolean existsById(String id) {
        Integer count = jdbc.queryForObject("SELECT COUNT(1) FROM agents WHERE id = ?", Integer.class, id);
        return count != null && count > 0;
    }

    private AgentRow map(ResultSet rs, int rowNum) throws SQLException {
        return new AgentRow(
                rs.getString("id"),
                rs.getString("name"),
                rs.getString("description"),
                rs.getString("status"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getString("langfuse_ciphertext"),
                rs.getString("langfuse_nonce"),
                rs.getString("langfuse_base_url"),
                rs.getString("langfuse_project_id"));
    }
}
