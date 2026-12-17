package com.seatwise.credit;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

/** 申诉工单：创建、查询、裁决；同一账本条目只允许一个未结工单（唯一索引兜底）。 */
@Repository
public class AppealRepository {

    public record Row(long id, long ledgerEntryId, String userId, String reasonType,
            String description, String status, String decision, String reply,
            String decidedBy, LocalDateTime decidedAt, LocalDateTime createdAt) {
    }

    private static final String SELECT = """
            SELECT id, ledger_entry_id, user_id, reason_type, description, status,
                   decision, reply, decided_by, decided_at, created_at
            FROM appeal
            """;

    private static final RowMapper<Row> MAPPER = (rs, index) -> new Row(
            rs.getLong("id"),
            rs.getLong("ledger_entry_id"),
            rs.getString("user_id"),
            rs.getString("reason_type"),
            rs.getString("description"),
            rs.getString("status"),
            rs.getString("decision"),
            rs.getString("reply"),
            rs.getString("decided_by"),
            rs.getTimestamp("decided_at") == null
                    ? null : rs.getTimestamp("decided_at").toLocalDateTime(),
            rs.getTimestamp("created_at").toLocalDateTime());

    private final JdbcTemplate jdbc;

    public AppealRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long insert(long ledgerEntryId, String userId, String reasonType, String description) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO appeal (ledger_entry_id, user_id, reason_type, description)
                    VALUES (?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, ledgerEntryId);
            statement.setString(2, userId);
            statement.setString(3, reasonType);
            statement.setString(4, description);
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("appeal id was not generated");
        }
        return key.longValue();
    }

    public Optional<Long> findOpenId(long ledgerEntryId) {
        List<Long> ids = jdbc.queryForList(
                "SELECT id FROM appeal WHERE ledger_entry_id = ? AND status = 'OPEN'",
                Long.class, ledgerEntryId);
        return ids.stream().findFirst();
    }

    public Optional<Row> findById(long id) {
        List<Row> rows = jdbc.query(SELECT + " WHERE id = ?", MAPPER, id);
        return rows.stream().findFirst();
    }

    /** 批量读取某个学生这些账本条目的申诉，按创建时间倒序；调用方取每项第一条作为当前状态。 */
    public List<Row> findByUserIdAndLedgerEntryIds(String userId, Collection<Long> ledgerEntryIds) {
        if (ledgerEntryIds.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(", ", Collections.nCopies(ledgerEntryIds.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(userId);
        args.addAll(ledgerEntryIds);
        return jdbc.query(SELECT + " WHERE user_id = ? AND ledger_entry_id IN ("
                + placeholders + ") ORDER BY created_at DESC, id DESC", MAPPER, args.toArray());
    }

    public List<Row> pageByUser(String userId, int limit, int offset) {
        return jdbc.query(SELECT + " WHERE user_id = ? ORDER BY created_at DESC, id DESC "
                + "LIMIT ? OFFSET ?", MAPPER, userId, limit, offset);
    }

    public long countByUser(String userId) {
        Long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM appeal WHERE user_id = ?", Long.class, userId);
        return total == null ? 0 : total;
    }

    public List<Row> adminPage(String status, int limit, int offset) {
        if (status == null) {
            return jdbc.query(SELECT + " ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?",
                    MAPPER, limit, offset);
        }
        return jdbc.query(SELECT + " WHERE status = ? ORDER BY created_at DESC, id DESC "
                + "LIMIT ? OFFSET ?", MAPPER, status, limit, offset);
    }

    public long adminCount(String status) {
        Long total = status == null
                ? jdbc.queryForObject("SELECT COUNT(*) FROM appeal", Long.class)
                : jdbc.queryForObject("SELECT COUNT(*) FROM appeal WHERE status = ?",
                        Long.class, status);
        return total == null ? 0 : total;
    }

    public int decide(long id, String status, String decision, String reply, String decidedBy) {
        return jdbc.update("""
                UPDATE appeal
                SET status = ?, decision = ?, reply = ?, decided_by = ?, decided_at = UTC_TIMESTAMP()
                WHERE id = ? AND status = 'OPEN'
                """, status, decision, reply, decidedBy, id);
    }
}
