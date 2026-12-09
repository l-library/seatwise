package com.seatwise.insight;

import java.sql.Timestamp;
import java.time.LocalDate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 把预约事实汇总进 zone_slot_metrics（区域 × 30 分钟 × 日），供看板与报表读取。 */
@Service
public class SummaryAggregationService {

    private final JdbcTemplate jdbc;

    public SummaryAggregationService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** @return 写入或更新的行数；重跑同一窗口结果不变（主键幂等）。 */
    @Transactional
    public int aggregate(LocalDate from, LocalDate toExclusive) {
        return jdbc.update("""
                INSERT INTO zone_slot_metrics
                    (zone_id, slot_start, duration_minutes, booked_count, used_count,
                     no_show_count, cancelled_count, violation_count, computed_at)
                SELECT s.zone_id,
                       b.slot_start,
                       TIMESTAMPDIFF(MINUTE, b.slot_start, b.slot_end),
                       COUNT(*),
                       SUM(CASE WHEN b.state = 'FINISHED' THEN 1 ELSE 0 END),
                       SUM(CASE WHEN b.state = 'NO_SHOW' THEN 1 ELSE 0 END),
                       SUM(CASE WHEN b.state = 'CANCELLED' THEN 1 ELSE 0 END),
                       SUM(CASE WHEN b.settle_reason IN ('NO_SHOW', 'AWAY_TIMEOUT')
                                THEN 1 ELSE 0 END),
                       UTC_TIMESTAMP()
                FROM booking b
                JOIN seat s ON s.id = b.seat_id
                WHERE b.slot_start >= ? AND b.slot_start < ?
                GROUP BY s.zone_id, b.slot_start,
                         TIMESTAMPDIFF(MINUTE, b.slot_start, b.slot_end)
                ON DUPLICATE KEY UPDATE
                    booked_count = VALUES(booked_count),
                    used_count = VALUES(used_count),
                    no_show_count = VALUES(no_show_count),
                    cancelled_count = VALUES(cancelled_count),
                    violation_count = VALUES(violation_count),
                    computed_at = VALUES(computed_at)
                """,
                Timestamp.valueOf(from.atStartOfDay()),
                Timestamp.valueOf(toExclusive.atStartOfDay()));
    }
}
