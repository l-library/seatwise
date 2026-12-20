package com.seatwise.insight;

import com.seatwise.prediction.PredictionProperties;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Reconstructs demand and hourly presence from one read-only, repeatable-read snapshot. */
@Service
public class ForecastHistoryService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final int DAYS = 28;
    private static final int MIN_GROUP = 5;

    public record Hour(LocalDateTime slotStart, double capacity, double occupied) {
    }

    public record Snapshot(LocalDate anchor, List<Double> demand, List<Hour> hours) {
        public double coverage() {
            return hours.size() / (double) (DAYS * 24);
        }
    }

    private record Event(String name, LocalDateTime at) {
    }

    private static final class Booking {
        private final String user;
        private final String zone;
        private final LocalDateTime start;
        private final LocalDateTime end;
        private final List<Event> events = new ArrayList<>();

        Booking(String user, String zone, LocalDateTime start, LocalDateTime end) {
            this.user = user;
            this.zone = zone;
            this.start = start;
            this.end = end;
        }
    }

    private final JdbcTemplate reader;
    private final TransactionTemplate transactions;
    private final Clock clock;

    @Autowired
    public ForecastHistoryService(PredictionProperties properties) {
        this(properties, Clock.systemUTC());
    }

    ForecastHistoryService(PredictionProperties properties, Clock clock) {
        this.clock = clock;
        if (properties.getReadonlyPassword().isBlank()) {
            reader = null;
            transactions = null;
            return;
        }
        var source = new DriverManagerDataSource(properties.getReadonlyUrl(),
                properties.getReadonlyUsername(), properties.getReadonlyPassword());
        reader = new JdbcTemplate(source);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
        transactions.setReadOnly(true);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public Optional<Snapshot> snapshot(String zoneId, LocalDate from) {
        if (reader == null) {
            return Optional.empty();
        }
        LocalDate today = LocalDate.now(clock.withZone(SHANGHAI));
        if (from != null && from.isAfter(today)) {
            return Optional.empty();
        }
        return Optional.ofNullable(transactions.execute(status -> {
            LocalDate anchor = from == null ? latestDay(zoneId, today) : from.minusDays(1);
            if (anchor == null) {
                return null;
            }
            LocalDate first = anchor.minusDays(DAYS - 1L);
            LocalDateTime begin = utc(first.atStartOfDay());
            LocalDateTime end = utc(anchor.plusDays(1).atStartOfDay());
            Double capacity = reader.query("""
                    SELECT active_seat_count FROM v_prediction_zone_capacity WHERE zone_id = ?
                    """, rs -> rs.next() ? rs.getDouble(1) : null, zoneId);
            if (capacity == null || capacity <= 0) {
                return null;
            }
            Map<Long, Booking> bookings = new HashMap<>();
            reader.query("""
                    SELECT booking_id, user_ref, zone_id, slot_start, slot_end, event_name, event_at
                    FROM v_forecast_presence_events
                    WHERE slot_start < ? AND slot_end > ? AND created_at < ? AND event_at < ?
                    ORDER BY booking_id, event_at, event_id
                    """, rs -> {
                        long id = rs.getLong("booking_id");
                        Booking booking = bookings.get(id);
                        if (booking == null) {
                            booking = new Booking(rs.getString("user_ref"), rs.getString("zone_id"),
                                    rs.getTimestamp("slot_start").toLocalDateTime(),
                                    rs.getTimestamp("slot_end").toLocalDateTime());
                            bookings.put(id, booking);
                        }
                        booking.events.add(new Event(rs.getString("event_name"),
                                rs.getTimestamp("event_at").toLocalDateTime()));
                    }, Timestamp.valueOf(end), Timestamp.valueOf(begin),
                    Timestamp.valueOf(end), Timestamp.valueOf(end));
            return aggregate(zoneId, anchor, capacity, bookings.values(), begin, end);
        }));
    }

    private LocalDate latestDay(String zoneId, LocalDate today) {
        Timestamp last = reader.queryForObject("""
                SELECT MAX(LEAST(slot_end, ?)) FROM v_forecast_presence_events
                WHERE zone_id = ? AND slot_start < ? AND event_at < ? AND created_at < ?
                """, Timestamp.class, Timestamp.valueOf(utc(today.atStartOfDay())), zoneId,
                Timestamp.valueOf(utc(today.atStartOfDay())), Timestamp.valueOf(utc(today.atStartOfDay())),
                Timestamp.valueOf(utc(today.atStartOfDay())));
        return last == null ? null : local(last.toLocalDateTime().minusNanos(1)).toLocalDate();
    }

    private static Snapshot aggregate(String zoneId, LocalDate anchor, double capacity,
            Iterable<Booking> bookings, LocalDateTime begin, LocalDateTime end) {
        Map<LocalDate, Set<String>> attendees = new HashMap<>();
        Map<LocalDate, Set<String>> observedDays = new HashMap<>();
        Map<LocalDateTime, Set<String>> observedHours = new HashMap<>();
        Map<LocalDateTime, Long> usedSeconds = new HashMap<>();
        for (Booking booking : bookings) {
            LocalDateTime start = booking.start.isAfter(begin) ? booking.start : begin;
            LocalDateTime finish = booking.end.isBefore(end) ? booking.end : end;
            // A recorded state is evidence of an observed booking, including an observed no-show.
            for (LocalDateTime hour = start.withMinute(0).withSecond(0).withNano(0);
                    hour.isBefore(finish); hour = hour.plusHours(1)) {
                LocalDateTime localHour = local(hour);
                observedDays.computeIfAbsent(localHour.toLocalDate(), ignored -> new HashSet<>())
                        .add(booking.user);
                if (booking.zone.equals(zoneId)) {
                    observedHours.computeIfAbsent(localHour, ignored -> new HashSet<>()).add(booking.user);
                }
            }
            boolean checkedIn = false;
            for (int index = 0; index < booking.events.size(); index++) {
                Event event = booking.events.get(index);
                if (!"STATE_IN_USE".equals(event.name())) {
                    continue;
                }
                if (!checkedIn) {
                    checkedIn = true;
                    if (!event.at().isBefore(begin) && event.at().isBefore(end)) {
                        attendees.computeIfAbsent(local(event.at()).toLocalDate(), ignored -> new HashSet<>())
                                .add(booking.user);
                    }
                }
                if (!booking.zone.equals(zoneId)) {
                    continue;
                }
                LocalDateTime next = index + 1 < booking.events.size()
                        ? booking.events.get(index + 1).at() : end;
                LocalDateTime left = event.at().isAfter(start) ? event.at() : start;
                LocalDateTime right = next.isBefore(finish) ? next : finish;
                while (left.isBefore(right)) {
                    LocalDateTime hour = left.withMinute(0).withSecond(0).withNano(0);
                    LocalDateTime until = hour.plusHours(1).isBefore(right) ? hour.plusHours(1) : right;
                    usedSeconds.merge(local(hour), Duration.between(left, until).getSeconds(), Long::sum);
                    left = until;
                }
            }
        }
        List<Double> demand = new ArrayList<>();
        List<Hour> hours = new ArrayList<>();
        for (LocalDate day = anchor.minusDays(DAYS - 1L); !day.isAfter(anchor); day = day.plusDays(1)) {
            if (observedDays.getOrDefault(day, Set.of()).size() < MIN_GROUP) {
                return null;
            }
            demand.add((double) attendees.getOrDefault(day, Set.of()).size());
            boolean observedZoneDay = false;
            for (int hour = 0; hour < 24; hour++) {
                LocalDateTime slot = day.atTime(hour, 0);
                if (observedHours.getOrDefault(slot, Set.of()).size() >= MIN_GROUP) {
                    observedZoneDay = true;
                    hours.add(new Hour(slot, capacity, usedSeconds.getOrDefault(slot, 0L) / 3600.0));
                }
            }
            if (!observedZoneDay) {
                return null;
            }
        }
        return new Snapshot(anchor, List.copyOf(demand), List.copyOf(hours));
    }

    private static LocalDateTime utc(LocalDateTime local) {
        return local.atZone(SHANGHAI).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    private static LocalDateTime local(LocalDateTime utc) {
        return utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(SHANGHAI).toLocalDateTime();
    }
}
