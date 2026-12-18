package com.seatwise.insight;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/** 看板与报表的数据访问：只读 zone_slot_metrics，容量来自 zone / seat。 */
@Repository
public class InsightRepository {

    public record SummaryRow(LocalDate day, String zoneId, long bookedMinutes, long usedMinutes,
            long noShowMinutes, long cancelledMinutes, long violationCount, long wasteMinutes) {
    }

    public record ZoneCapacity(String zoneId, long activeSeats, long openMinutes) {
    }

    private static final RowMapper<SummaryRow> SUMMARY_MAPPER = (rs, index) -> new SummaryRow(
            rs.getDate("metric_day").toLocalDate(),
            rs.getString("zone_id"),
            rs.getLong("booked_minutes"),
            rs.getLong("used_minutes"),
            rs.getLong("no_show_minutes"),
            rs.getLong("cancelled_minutes"),
            rs.getLong("violation_count"), rs.getLong("waste_minutes"));

    private final JdbcTemplate jdbc;

    public InsightRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<SummaryRow> summary(LocalDate from, LocalDate to, String zoneId) {
        StringBuilder sql = new StringBuilder("""
                SELECT DATE(slot_start) AS metric_day, zone_id,
                       SUM(booked_count * duration_minutes) AS booked_minutes,
                       SUM(used_minutes) AS used_minutes,
                       SUM(no_show_count * duration_minutes) AS no_show_minutes,
                       SUM(cancelled_count * duration_minutes) AS cancelled_minutes,
                       SUM(violation_count) AS violation_count,
                       SUM(waste_minutes) AS waste_minutes
                FROM zone_slot_metrics
                WHERE slot_start >= ? AND slot_start < ?
                """);
        List<Object> args = new ArrayList<>();
        args.add(Timestamp.valueOf(from.atStartOfDay()));
        args.add(Timestamp.valueOf(to.atStartOfDay()));
        if (zoneId != null && !zoneId.isBlank()) {
            sql.append(" AND zone_id = ?");
            args.add(zoneId);
        }
        sql.append(" GROUP BY DATE(slot_start), zone_id ORDER BY metric_day, zone_id");
        return jdbc.query(sql.toString(), SUMMARY_MAPPER, args.toArray());
    }

    public List<ZoneCapacity> capacities(String zoneId) {
        StringBuilder sql = new StringBuilder("""
                SELECT z.id AS zone_id,
                       COALESCE(SUM(s.status = 'ACTIVE'), 0) AS active_seats,
                       TIMESTAMPDIFF(MINUTE, z.open_from, z.open_to) AS open_minutes
                FROM zone z
                LEFT JOIN seat s ON s.zone_id = z.id
                """);
        List<Object> args = new ArrayList<>();
        if (zoneId != null && !zoneId.isBlank()) {
            sql.append(" WHERE z.id = ?");
            args.add(zoneId);
        }
        sql.append(" GROUP BY z.id, z.open_from, z.open_to");
        return jdbc.query(sql.toString(), (rs, index) -> new ZoneCapacity(
                rs.getString("zone_id"),
                rs.getLong("active_seats"),
                rs.getLong("open_minutes")), args.toArray());
    }
}
