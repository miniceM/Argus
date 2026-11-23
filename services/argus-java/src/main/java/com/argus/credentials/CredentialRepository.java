package com.argus.credentials;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 凭据表。只存密文与不可逆提示，不存明文。 */
@Repository
public class CredentialRepository {

    public record CredentialRow(
            String id,
            String name,
            String kind,
            String ciphertext,
            String nonce,
            String hint,
            String status,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {
    }

    private final JdbcTemplate jdbc;

    public CredentialRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(CredentialRow row) {
        jdbc.update(
                """
                INSERT INTO credentials
                  (id, name, kind, ciphertext, nonce, hint, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                row.id(),
                row.name(),
                row.kind(),
                row.ciphertext(),
                row.nonce(),
                row.hint(),
                row.status(),
                row.createdAt(),
                row.updatedAt());
    }

    public Optional<CredentialRow> findById(String id) {
        return jdbc.query("SELECT * FROM credentials WHERE id = ?", this::map, id).stream().findFirst();
    }

    public List<CredentialRow> findAll() {
        return jdbc.query("SELECT * FROM credentials ORDER BY created_at DESC", this::map);
    }

    public boolean existsById(String id) {
        Integer count = jdbc.queryForObject("SELECT COUNT(1) FROM credentials WHERE id = ?", Integer.class, id);
        return count != null && count > 0;
    }

    public void deleteById(String id) {
        jdbc.update("DELETE FROM credentials WHERE id = ?", id);
    }

    private CredentialRow map(ResultSet rs, int rowNum) throws SQLException {
        return new CredentialRow(
                rs.getString("id"),
                rs.getString("name"),
                rs.getString("kind"),
                rs.getString("ciphertext"),
                rs.getString("nonce"),
                rs.getString("hint"),
                rs.getString("status"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }
}
