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

    public record AgentRow(
            String id, String name, String description, String status, OffsetDateTime createdAt) {
    }

    private final JdbcTemplate jdbc;

    public AgentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(AgentRow row) {
        jdbc.update(
                "INSERT INTO agents (id, name, description, status, created_at) VALUES (?, ?, ?, ?, ?)",
                row.id(), row.name(), row.description(), row.status(), row.createdAt());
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
                rs.getObject("created_at", OffsetDateTime.class));
    }
}
