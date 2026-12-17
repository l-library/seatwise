package com.seatwise.policy;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Reads the fake/observed history log used by the online C3 simulator. */
@Repository
public class SimulationHistoryRepository {

    public record LogRow(LocalDateTime slotStart, String zoneId, double capacity,
            double occupied, int sampleCount, String source) {
    }

    private final JdbcTemplate jdbc;

    public SimulationHistoryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<LogRow> between(LocalDate from, LocalDate to) {
        return jdbc.query("""
                SELECT slot_start, zone_id, capacity, occupied, sample_count, source
                FROM simulation_history_log
                WHERE slot_start >= ? AND slot_start < ?
                ORDER BY zone_id, slot_start
                """, (rs, rowNumber) -> new LogRow(
                rs.getTimestamp("slot_start").toLocalDateTime(),
                rs.getString("zone_id"),
                rs.getDouble("capacity"),
                rs.getDouble("occupied"),
                rs.getInt("sample_count"),
                rs.getString("source")),
                Timestamp.valueOf(from.atStartOfDay()),
                Timestamp.valueOf(to.atStartOfDay()));
    }
}
