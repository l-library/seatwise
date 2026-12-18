package com.seatwise.policy;

import com.seatwise.prediction.PredictionProperties;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Repository;

/**
 * Reads recorded booking history through the read-only simulation views.
 * The app account never reads these business rows directly for simulation.
 */
@Repository
public class SimulationHistoryRepository {

    public record HistoryWindow(LocalDate from, LocalDate to) {
    }

    public record Event(String name, LocalDateTime at, long id) {
    }

    public record Booking(long id, String userRef, String zoneId, LocalDateTime slotStart,
            LocalDateTime slotEnd, String state, String settleReason, LocalDateTime createdAt,
            List<Event> events) {
    }

    public record ZoneCapacity(String zoneId, int activeSeats, int openMinutes) {
    }

    private record RawRow(long bookingId, String userRef, String zoneId,
            LocalDateTime slotStart, LocalDateTime slotEnd, String state, String settleReason,
            LocalDateTime createdAt, String eventName, LocalDateTime eventAt, long eventId) {
    }

    private static final class BookingBuilder {
        private final long id;
        private final String userRef;
        private final String zoneId;
        private final LocalDateTime slotStart;
        private final LocalDateTime slotEnd;
        private final String state;
        private final String settleReason;
        private final LocalDateTime createdAt;
        private final List<Event> events = new ArrayList<>();

        private BookingBuilder(RawRow row) {
            this.id = row.bookingId();
            this.userRef = row.userRef();
            this.zoneId = row.zoneId();
            this.slotStart = row.slotStart();
            this.slotEnd = row.slotEnd();
            this.state = row.state();
            this.settleReason = row.settleReason();
            this.createdAt = row.createdAt();
        }

        private Booking build() {
            return new Booking(id, userRef, zoneId, slotStart, slotEnd, state, settleReason,
                    createdAt, List.copyOf(events));
        }
    }

    private final JdbcTemplate reader;

    public SimulationHistoryRepository(PredictionProperties properties) {
        if (properties.getReadonlyPassword().isBlank()) {
            reader = null;
            return;
        }
        DriverManagerDataSource source = new DriverManagerDataSource();
        source.setUrl(properties.getReadonlyUrl());
        source.setUsername(properties.getReadonlyUsername());
        source.setPassword(properties.getReadonlyPassword());
        reader = new JdbcTemplate(source);
    }

    public Optional<HistoryWindow> historyWindow() {
        JdbcTemplate jdbc = requireReader();
        LocalDateTime todayStart = LocalDate.now(ZoneOffset.UTC).atStartOfDay();
        return jdbc.query("""
                SELECT MIN(slot_start) AS first_slot, MAX(slot_start) AS last_slot
                FROM v_simulation_booking_events
                WHERE slot_start < ?
                """, rs -> {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    Timestamp first = rs.getTimestamp("first_slot");
                    Timestamp last = rs.getTimestamp("last_slot");
                    if (first == null || last == null) {
                        return Optional.empty();
                    }
                    return Optional.of(new HistoryWindow(
                            first.toLocalDateTime().toLocalDate(),
                            last.toLocalDateTime().toLocalDate().plusDays(1)));
                }, Timestamp.valueOf(todayStart));
    }

    public List<Booking> between(LocalDate from, LocalDate to) {
        JdbcTemplate jdbc = requireReader();
        List<RawRow> rows = jdbc.query("""
                SELECT booking_id, user_ref, zone_id, slot_start, slot_end, state,
                       settle_reason, created_at, event_name, event_at, event_id
                FROM v_simulation_booking_events
                WHERE slot_start >= ? AND slot_start < ?
                ORDER BY booking_id, event_at, event_id
                """, (rs, rowNum) -> {
                    Timestamp slotStart = rs.getTimestamp("slot_start");
                    Timestamp slotEnd = rs.getTimestamp("slot_end");
                    Timestamp createdAt = rs.getTimestamp("created_at");
                    Timestamp eventAt = rs.getTimestamp("event_at");
                    return new RawRow(
                            rs.getLong("booking_id"),
                            rs.getString("user_ref"),
                            rs.getString("zone_id"),
                            slotStart == null ? null : slotStart.toLocalDateTime(),
                            slotEnd == null ? null : slotEnd.toLocalDateTime(),
                            rs.getString("state"),
                            rs.getString("settle_reason"),
                            createdAt == null ? null : createdAt.toLocalDateTime(),
                            rs.getString("event_name"),
                            eventAt == null ? null : eventAt.toLocalDateTime(),
                            rs.getLong("event_id"));
                }, Timestamp.valueOf(from.atStartOfDay()), Timestamp.valueOf(to.atStartOfDay()));
        Map<Long, BookingBuilder> builders = new LinkedHashMap<>();
        for (RawRow row : rows) {
            BookingBuilder builder = builders.computeIfAbsent(row.bookingId(),
                    ignored -> new BookingBuilder(row));
            if (row.eventName() != null && row.eventAt() != null) {
                builder.events.add(new Event(row.eventName(), row.eventAt(), row.eventId()));
            }
        }
        return builders.values().stream().map(BookingBuilder::build).toList();
    }

    public List<ZoneCapacity> capacities() {
        JdbcTemplate jdbc = requireReader();
        return jdbc.query("""
                SELECT zone_id, active_seats, open_minutes
                FROM v_simulation_zone_capacity
                ORDER BY zone_id
                """, (rs, rowNum) -> new ZoneCapacity(
                rs.getString("zone_id"),
                rs.getInt("active_seats"),
                rs.getInt("open_minutes")));
    }

    public record KthObservation(LocalDateTime slotStart, double capacity, double occupied) {
    }

    /** The legacy KTH 30-minute occupancy table remains the long-horizon v1 baseline source. */
    public List<KthObservation> kthOccupancy(String zoneId, LocalDate from, LocalDate toExclusive) {
        return requireReader().query("""
                SELECT slot_start, capacity, occupied
                FROM simulation_history_log
                WHERE zone_id = ? AND source = 'KTH_FAKE'
                  AND slot_start >= ? AND slot_start < ?
                ORDER BY slot_start
                """, (rs, rowNum) -> new KthObservation(
                rs.getTimestamp("slot_start").toLocalDateTime(),
                rs.getDouble("capacity"),
                rs.getDouble("occupied")),
                zoneId,
                Timestamp.valueOf(from.atStartOfDay()),
                Timestamp.valueOf(toExclusive.atStartOfDay()));
    }

    private JdbcTemplate requireReader() {
        if (reader == null) {
            throw new IllegalStateException("simulation reader account is not configured");
        }
        return reader;
    }
}
