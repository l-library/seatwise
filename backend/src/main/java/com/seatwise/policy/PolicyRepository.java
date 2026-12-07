package com.seatwise.policy;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/** 政策版本表：历史版本只读，生效指针靠 active_slot 唯一索引保证（ADR-5）。 */
@Repository
public class PolicyRepository {

    public record Row(int version, String params, String status, LocalDateTime effectiveAt,
            String operator, String reason, LocalDateTime createdAt) {
    }

    private static final String SELECT = """
            SELECT version, params, status, effective_at, operator, reason, created_at
            FROM policy_version
            """;

    private static final RowMapper<Row> MAPPER = (rs, index) -> new Row(
            rs.getInt("version"),
            rs.getString("params"),
            rs.getString("status"),
            rs.getTimestamp("effective_at") == null
                    ? null : rs.getTimestamp("effective_at").toLocalDateTime(),
            rs.getString("operator"),
            rs.getString("reason"),
            rs.getTimestamp("created_at").toLocalDateTime());

    private final JdbcTemplate jdbc;

    public PolicyRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Row> findActive() {
        List<Row> rows = jdbc.query(SELECT + " WHERE status = 'ACTIVE'", MAPPER);
        return rows.stream().findFirst();
    }

    public Optional<Row> findByVersion(int version) {
        List<Row> rows = jdbc.query(SELECT + " WHERE version = ?", MAPPER, version);
        return rows.stream().findFirst();
    }

    public List<Row> page(int limit, int offset) {
        return jdbc.query(SELECT + " ORDER BY version DESC LIMIT ? OFFSET ?",
                MAPPER, limit, offset);
    }

    public long count() {
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM policy_version", Long.class);
        return total == null ? 0 : total;
    }

    public int nextVersion() {
        Integer max = jdbc.queryForObject(
                "SELECT COALESCE(MAX(version), 0) + 1 FROM policy_version", Integer.class);
        return max == null ? 1 : max;
    }

    public void insertDraft(int version, String paramsJson, String operator, String reason) {
        jdbc.update("""
                INSERT INTO policy_version (version, params, status, operator, reason)
                VALUES (?, ?, 'DRAFT', ?, ?)
                """, version, paramsJson, operator, reason);
    }

    public int supersedeActive() {
        return jdbc.update("UPDATE policy_version SET status = 'SUPERSEDED' WHERE status = 'ACTIVE'");
    }

    public int activate(int version) {
        return jdbc.update("""
                UPDATE policy_version
                SET status = 'ACTIVE', effective_at = UTC_TIMESTAMP()
                WHERE version = ? AND status <> 'ACTIVE'
                """, version);
    }
}
