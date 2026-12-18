package com.seatwise.insight;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 使用状态事件计算实际在座时长，按半小时时段切分，跨日预约分别归属各日。 */
@Service
public class SummaryAggregationService {

    private record Key(String zone, LocalDateTime start) {
    }

    private record Event(String state, LocalDateTime at) {
    }

    private final JdbcTemplate jdbc;

    public SummaryAggregationService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<LocalDate> firstDay() {
        Timestamp first = jdbc.queryForObject("SELECT MIN(slot_start) FROM booking", Timestamp.class);
        return first == null ? Optional.empty() : Optional.of(first.toLocalDateTime().toLocalDate());
    }

    @Transactional
    public int aggregate(LocalDate from, LocalDate toExclusive) {
        LocalDateTime begin = from.atStartOfDay();
        LocalDateTime end = toExclusive.atStartOfDay();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        Map<Long, List<Event>> events = new HashMap<>();
        jdbc.query("""
                SELECT e.booking_id, e.event, e.at FROM booking_event e
                JOIN booking b ON b.id = e.booking_id
                WHERE b.slot_start < ? AND b.slot_end > ? AND e.event LIKE 'STATE_%'
                ORDER BY e.booking_id, e.at, e.id
                """, rs -> {
                    events.computeIfAbsent(rs.getLong("booking_id"), ignored -> new ArrayList<>())
                            .add(new Event(rs.getString("event"), rs.getTimestamp("at").toLocalDateTime()));
                }, Timestamp.valueOf(end), Timestamp.valueOf(begin));
        Map<Key, long[]> totals = new LinkedHashMap<>();
        jdbc.query("""
                SELECT b.*, s.zone_id FROM booking b JOIN seat s ON s.id = b.seat_id
                WHERE b.slot_start < ? AND b.slot_end > ?
                """, rs -> {
                    LocalDateTime start = rs.getTimestamp("slot_start").toLocalDateTime();
                    LocalDateTime finish = rs.getTimestamp("slot_end").toLocalDateTime();
                    LocalDateTime deadline = rs.getTimestamp("check_in_deadline").toLocalDateTime();
                    List<Event> timeline = events.getOrDefault(rs.getLong("id"), List.of());
                    String state = rs.getString("state");
                    String reason = rs.getString("settle_reason");
                    LocalDateTime firstSlot = start.withMinute(start.getMinute() / 30 * 30)
                            .withSecond(0).withNano(0);
                    for (LocalDateTime slot = firstSlot; slot.isBefore(finish) && slot.isBefore(end);
                            slot = slot.plusMinutes(30)) {
                        if (slot.isBefore(begin)) {
                            continue;
                        }
                        LocalDateTime slotEnd = slot.plusMinutes(30);
                        Key key = new Key(rs.getString("zone_id"), slot);
                        long[] values = totals.computeIfAbsent(key, ignored -> new long[7]);
                        values[0]++;
                        values[2] += "NO_SHOW".equals(state) ? 1 : 0;
                        values[3] += "CANCELLED".equals(state) ? 1 : 0;
                        if (slot.equals(firstSlot) && ("NO_SHOW".equals(reason) || "AWAY_TIMEOUT".equals(reason))) {
                            values[4]++;
                        }
                        long used = 0;
                        for (int index = 0; index < timeline.size(); index++) {
                            Event event = timeline.get(index);
                            LocalDateTime next = index + 1 < timeline.size() ? timeline.get(index + 1).at() : now;
                            LocalDateTime until = next.isBefore(finish) ? next : finish;
                            if ("STATE_IN_USE".equals(event.state())) {
                                used += overlap(event.at(), until, slot, slotEnd);
                            } else if ("STATE_AWAY".equals(event.state()) && "AWAY_TIMEOUT".equals(reason)) {
                                values[6] += overlap(event.at(), until, slot, slotEnd);
                            }
                        }
                        values[5] += used;
                        values[1] += used > 0 ? 1 : 0;
                        if ("NO_SHOW".equals(state)) {
                            values[6] += overlap(start, deadline.isBefore(finish) ? deadline : finish, slot, slotEnd);
                        }
                    }
                }, Timestamp.valueOf(end), Timestamp.valueOf(begin));
        jdbc.update("DELETE FROM zone_slot_metrics WHERE slot_start >= ? AND slot_start < ?",
                Timestamp.valueOf(begin), Timestamp.valueOf(end));
        List<Object[]> rows = new ArrayList<>();
        totals.forEach((key, values) -> rows.add(new Object[]{key.zone(), Timestamp.valueOf(key.start()),
                30, values[0], values[1], values[2], values[3], values[4], values[5], values[6]}));
        jdbc.batchUpdate("""
                INSERT INTO zone_slot_metrics (zone_id, slot_start, duration_minutes,
                    booked_count, used_count, no_show_count, cancelled_count, violation_count,
                    used_minutes, waste_minutes)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, rows);
        return rows.size();
    }

    private static long overlap(LocalDateTime start, LocalDateTime end,
            LocalDateTime slot, LocalDateTime slotEnd) {
        LocalDateTime left = start.isAfter(slot) ? start : slot;
        LocalDateTime right = end.isBefore(slotEnd) ? end : slotEnd;
        return Math.max(0, Duration.between(left, right).toMinutes());
    }
}
