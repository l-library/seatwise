package com.seatwise.credit;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/** 信用账本只追加：写入口只有 insert，靠 idempotency_key 唯一索引去重。 */
@Repository
public class CreditLedgerRepository {

    public record Row(long id, String userId, String reason, String ruleCode, String bookingId,
            Integer policyVersion, int delta, Long reversalOf, String description,
            LocalDateTime at, int scoreAfter) {
    }

    private static final String SELECT_WITH_SCORE = """
            SELECT l.id, l.user_id, l.reason, l.rule_code, l.booking_id, l.policy_version, l.delta,
                   l.reversal_of, l.description, l.at,
                   LEAST(100, GREATEST(0, 100 + (
                       SELECT COALESCE(SUM(p.delta), 0) FROM credit_ledger p
                       WHERE p.user_id = l.user_id AND p.at >= TIMESTAMPADD(DAY, -180, l.at)
                         AND (p.at < l.at OR (p.at = l.at AND p.id <= l.id))
                   ))) AS score_after
            FROM credit_ledger l
            """;

    private static final RowMapper<Row> MAPPER = (rs, index) -> new Row(
            rs.getLong("id"),
            rs.getString("user_id"),
            rs.getString("reason"),
            rs.getString("rule_code"),
            rs.getString("booking_id"),
            rs.getObject("policy_version", Integer.class),
            rs.getInt("delta"),
            rs.getObject("reversal_of", Long.class),
            rs.getString("description"),
            rs.getTimestamp("at").toLocalDateTime(),
            rs.getInt("score_after"));

    private final JdbcTemplate jdbc;

    public CreditLedgerRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean insert(String userId, String reasonCode, String ruleCode, String bookingId,
            Integer policyVersion, int delta, Long reversalOf, String description,
            String idempotencyKey) {
        try {
            jdbc.update("""
                    INSERT INTO credit_ledger
                        (user_id, reason, rule_code, booking_id, policy_version, delta,
                         reversal_of, description, idempotency_key)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, userId, reasonCode, ruleCode, bookingId, policyVersion, delta,
                    reversalOf, description, idempotencyKey);
            return true;
        } catch (DuplicateKeyException ex) {
            return false;
        }
    }

    public Optional<Row> findById(long id) {
        List<Row> rows = jdbc.query(
                "SELECT * FROM (" + SELECT_WITH_SCORE + ") t WHERE t.id = ?", MAPPER, id);
        return rows.stream().findFirst();
    }

    /** 该账本条目是否已被冲正（评审 P0-1）：存在 reversal_of 指向它的条目即为已撤销。 */
    public boolean existsReversalOf(long entryId) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM credit_ledger WHERE reversal_of = ?", Long.class, entryId);
        return count != null && count > 0;
    }

    /**
     * 批量读取某个学生若干预约的账本行（含冲正行）；既按 booking_id 直接匹配，
     * 也纳入 reversal_of 指向这些预约原条目的冲正行，避免冲正行缺少 booking_id 时漏判。
     */
    public List<Row> findByUserIdAndBookingIds(String userId, Collection<String> bookingIds) {
        if (bookingIds.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(", ", Collections.nCopies(bookingIds.size(), "?"));
        String sql = """
                SELECT l.id, l.user_id, l.reason, l.rule_code, l.booking_id, l.policy_version,
                       l.delta, l.reversal_of, l.description, l.at, 0 AS score_after
                FROM credit_ledger l
                WHERE l.user_id = ?
                  AND (l.booking_id IN (%s)
                       OR l.reversal_of IN (
                           SELECT o.id FROM credit_ledger o
                           WHERE o.user_id = ? AND o.booking_id IN (%s)
                       ))
                ORDER BY l.at DESC, l.id DESC
                """.formatted(placeholders, placeholders);
        List<Object> args = new ArrayList<>();
        args.add(userId);
        args.addAll(bookingIds);
        args.add(userId);
        args.addAll(bookingIds);
        return jdbc.query(sql, MAPPER, args.toArray());
    }

    public List<Row> page(String userId, int limit, int offset) {
        String sql = "SELECT * FROM (" + SELECT_WITH_SCORE + ") t WHERE t.user_id = ? "
                + "ORDER BY t.at DESC, t.id DESC LIMIT ? OFFSET ?";
        return jdbc.query(sql, MAPPER, userId, limit, offset);
    }

    public long count(String userId) {
        Long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM credit_ledger WHERE user_id = ?", Long.class, userId);
        return total == null ? 0 : total;
    }

    public int score(String userId, int windowDays) {
        LocalDateTime cutoff = LocalDateTime.now(ZoneOffset.UTC).minusDays(windowDays);
        Integer sum = jdbc.queryForObject("""
                SELECT COALESCE(SUM(delta), 0)
                FROM credit_ledger
                WHERE user_id = ? AND at >= ?
                """, Integer.class, userId, cutoff);
        return Math.clamp(100 + (sum == null ? 0 : sum), 0, 100);
    }

    public Optional<LocalDateTime> lastAt(String userId) {
        Timestamp last = jdbc.queryForObject(
                "SELECT MAX(at) FROM credit_ledger WHERE user_id = ?", Timestamp.class, userId);
        return last == null ? Optional.empty() : Optional.of(last.toLocalDateTime());
    }
}
