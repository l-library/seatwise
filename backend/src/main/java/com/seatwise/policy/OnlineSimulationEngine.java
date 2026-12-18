package com.seatwise.policy;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;

/** Replays recorded booking, check-in, away and release events under two policies. */
@Service
public class OnlineSimulationEngine {

    public static final String MODEL_VERSION = "booking-replay-v1";
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    public record ReplayPolicy(int gracePeriodMinutes, int awayTimeoutMinutes,
            int maxSingleBookingMinutes, int maxDailyBookingMinutes) {
    }

    public record ResultRow(String key, double baseline, double candidate, double delta,
            String unit) {
    }

    public record Run(List<ResultRow> results, double coverage, boolean directionOnly,
            List<String> dataNotes, String modelVersion, int bookings, int events, int days) {
    }

    private record Metrics(double utilization, double wasteSeatMinutes,
            double missedCheckInRate, double rejectedBookingRate) {
    }

    private record DailyKey(String userRef, LocalDate businessDay) {
    }

    public Optional<Run> simulate(LocalDate from, LocalDate to, ReplayPolicy baseline,
            ReplayPolicy candidate) {
        List<SimulationHistoryRepository.Booking> bookings = history.between(from, to);
        if (bookings.isEmpty()) {
            return Optional.empty();
        }
        List<SimulationHistoryRepository.ZoneCapacity> capacities = history.capacities();
        int days = (int) ChronoUnit.DAYS.between(from, to);
        Metrics baselineMetrics = replay(bookings, capacities, from, to, days, baseline);
        Metrics candidateMetrics = replay(bookings, capacities, from, to, days, candidate);
        List<ResultRow> results = List.of(
                row("effective_utilization", baselineMetrics.utilization(),
                        candidateMetrics.utilization(), "ratio"),
                row("waste_seat_minutes", baselineMetrics.wasteSeatMinutes(),
                        candidateMetrics.wasteSeatMinutes(), "seat_minutes"),
                row("missed_check_in_rate", baselineMetrics.missedCheckInRate(),
                        candidateMetrics.missedCheckInRate(), "ratio"),
                row("rejected_booking_rate", baselineMetrics.rejectedBookingRate(),
                        candidateMetrics.rejectedBookingRate(), "ratio"));
        Set<LocalDate> observedDays = new HashSet<>();
        int eventCount = 0;
        for (SimulationHistoryRepository.Booking booking : bookings) {
            observedDays.add(booking.slotStart().toLocalDate());
            eventCount += booking.events().size();
        }
        double coverage = Math.min(1.0, (double) observedDays.size() / days);
        List<String> notes = List.of(
                "重放窗口 " + from + " 至 " + to + "（UTC 日期，结束日不含），共 " + days
                        + " 天，读取 " + bookings.size() + " 条预约和 " + eventCount + " 条状态事件。",
                "容量口径为各区域启用座位数 × 每日开放分钟数 × 窗口天数；有效利用按实际在座区间累计，"
                        + "暂离返回超过候选超时后不计入在座时间。",
                "基线为当前生效政策，候选为叠加本次修改后的政策；覆盖率按有预约记录的日期占比计算。");
        return Optional.of(new Run(results, round(coverage), false, notes, MODEL_VERSION,
                bookings.size(), eventCount, days));
    }

    public Map<String, Object> historyWindow() {
        Map<String, Object> window = new LinkedHashMap<>();
        Optional<SimulationHistoryRepository.HistoryWindow> range = history.historyWindow();
        window.put("from", range.map(value -> value.from().toString()).orElse(""));
        window.put("to", range.map(value -> value.to().toString()).orElse(""));
        return window;
    }

    private final SimulationHistoryRepository history;

    public OnlineSimulationEngine(SimulationHistoryRepository history) {
        this.history = history;
    }

    private Metrics replay(List<SimulationHistoryRepository.Booking> bookings,
            List<SimulationHistoryRepository.ZoneCapacity> capacities, LocalDate from,
            LocalDate to, int days, ReplayPolicy policy) {
        double capacityMinutes = 0.0;
        for (SimulationHistoryRepository.ZoneCapacity zone : capacities) {
            if (zone.activeSeats() > 0 && zone.openMinutes() > 0) {
                capacityMinutes += (double) zone.activeSeats() * zone.openMinutes() * days;
            }
        }
        List<SimulationHistoryRepository.Booking> ordered = new ArrayList<>(bookings);
        ordered.sort(Comparator.comparing(SimulationHistoryRepository.Booking::createdAt)
                .thenComparingLong(SimulationHistoryRepository.Booking::id));
        LocalDateTime windowStart = from.atStartOfDay();
        LocalDateTime windowEnd = to.atStartOfDay();
        Map<DailyKey, Integer> admittedByDay = new HashMap<>();
        int observed = ordered.size();
        int admitted = 0;
        int rejected = 0;
        int missed = 0;
        double usedMinutes = 0.0;
        for (SimulationHistoryRepository.Booking booking : ordered) {
            int duration = (int) ChronoUnit.MINUTES.between(booking.slotStart(),
                    booking.slotEnd());
            if (duration > policy.maxSingleBookingMinutes()) {
                rejected++;
                continue;
            }
            Map<LocalDate, Integer> requestedByDay = businessDayOverlap(booking.slotStart(),
                    booking.slotEnd());
            boolean exceedsDaily = false;
            for (Map.Entry<LocalDate, Integer> entry : requestedByDay.entrySet()) {
                DailyKey key = new DailyKey(booking.userRef(), entry.getKey());
                if (admittedByDay.getOrDefault(key, 0) + entry.getValue()
                        > policy.maxDailyBookingMinutes()) {
                    exceedsDaily = true;
                    break;
                }
            }
            if (exceedsDaily) {
                rejected++;
                continue;
            }
            for (Map.Entry<LocalDate, Integer> entry : requestedByDay.entrySet()) {
                DailyKey key = new DailyKey(booking.userRef(), entry.getKey());
                admittedByDay.merge(key, entry.getValue(), Integer::sum);
            }
            admitted++;
            List<SimulationHistoryRepository.Event> events = new ArrayList<>(booking.events());
            events.sort(Comparator.comparing(SimulationHistoryRepository.Event::at)
                    .thenComparingLong(SimulationHistoryRepository.Event::id));
            int checkInIndex = -1;
            LocalDateTime checkInAt = null;
            for (int index = 0; index < events.size(); index++) {
                SimulationHistoryRepository.Event event = events.get(index);
                if ("STATE_IN_USE".equals(event.name())) {
                    checkInIndex = index;
                    checkInAt = event.at();
                    break;
                }
            }
            LocalDateTime deadline = booking.slotStart()
                    .plusMinutes(policy.gracePeriodMinutes());
            if (checkInAt == null || checkInAt.isBefore(booking.slotStart())
                    || !checkInAt.isBefore(deadline)) {
                missed++;
                continue;
            }
            usedMinutes += occupiedMinutes(booking, events, checkInIndex,
                    policy.awayTimeoutMinutes(), windowStart, windowEnd);
        }
        double utilization = capacityMinutes == 0.0
                ? 0.0 : clampRatio(usedMinutes / capacityMinutes);
        double waste = Math.max(0.0, capacityMinutes - usedMinutes);
        double missedRate = admitted == 0 ? 0.0 : (double) missed / admitted;
        double rejectedRate = observed == 0 ? 0.0 : (double) rejected / observed;
        return new Metrics(utilization, waste, missedRate, rejectedRate);
    }

    private double occupiedMinutes(SimulationHistoryRepository.Booking booking,
            List<SimulationHistoryRepository.Event> events, int checkInIndex,
            int awayTimeoutMinutes, LocalDateTime windowStart, LocalDateTime windowEnd) {
        if (booking.slotStart() == null || booking.slotEnd() == null) {
            return 0.0;
        }
        LocalDateTime boundsStart = booking.slotStart().isBefore(windowStart)
                ? windowStart : booking.slotStart();
        LocalDateTime boundsEnd = booking.slotEnd().isAfter(windowEnd)
                ? windowEnd : booking.slotEnd();
        if (!boundsEnd.isAfter(boundsStart)) {
            return 0.0;
        }
        LocalDateTime intervalStart = events.get(checkInIndex).at();
        if (intervalStart.isBefore(boundsStart)) {
            intervalStart = boundsStart;
        }
        String state = "IN_USE";
        LocalDateTime awayStartedAt = null;
        double used = 0.0;
        boolean ended = false;
        for (int index = checkInIndex + 1; index < events.size() && !ended; index++) {
            SimulationHistoryRepository.Event event = events.get(index);
            LocalDateTime at = event.at();
            switch (event.name()) {
                case "STATE_AWAY" -> {
                    if ("IN_USE".equals(state)) {
                        used += clampedMinutes(intervalStart, at, boundsStart, boundsEnd);
                        state = "AWAY";
                        awayStartedAt = at;
                        if (!at.isBefore(boundsEnd)) {
                            ended = true;
                        }
                    }
                }
                case "STATE_IN_USE" -> {
                    if ("AWAY".equals(state)) {
                        LocalDateTime timeoutAt = awayStartedAt.plusMinutes(awayTimeoutMinutes);
                        if (!at.isBefore(timeoutAt)) {
                            ended = true;
                        } else {
                            state = "IN_USE";
                            intervalStart = at;
                            if (!at.isBefore(boundsEnd)) {
                                ended = true;
                            }
                        }
                    }
                }
                case "STATE_FINISHED" -> {
                    if ("IN_USE".equals(state)) {
                        used += clampedMinutes(intervalStart, at, boundsStart, boundsEnd);
                    }
                    ended = true;
                }
                case "STATE_NO_SHOW", "STATE_CANCELLED" -> {
                    if ("IN_USE".equals(state)) {
                        used += clampedMinutes(intervalStart, at, boundsStart, boundsEnd);
                    }
                    ended = true;
                }
                default -> {
                }
            }
        }
        if (!ended && "IN_USE".equals(state)) {
            used += clampedMinutes(intervalStart, boundsEnd, boundsStart, boundsEnd);
        }
        return used;
    }

    private static double clampedMinutes(LocalDateTime from, LocalDateTime to,
            LocalDateTime boundsStart, LocalDateTime boundsEnd) {
        LocalDateTime start = from.isBefore(boundsStart) ? boundsStart : from;
        LocalDateTime end = to.isAfter(boundsEnd) ? boundsEnd : to;
        if (!end.isAfter(start)) {
            return 0.0;
        }
        return Duration.between(start, end).toMillis() / 60_000.0;
    }

    private static Map<LocalDate, Integer> businessDayOverlap(LocalDateTime startUtc,
            LocalDateTime endUtc) {
        Map<LocalDate, Integer> overlap = new LinkedHashMap<>();
        if (startUtc == null || endUtc == null || !endUtc.isAfter(startUtc)) {
            return overlap;
        }
        LocalDate firstDay = startUtc.atOffset(ZoneOffset.UTC)
                .atZoneSameInstant(BUSINESS_ZONE).toLocalDate();
        LocalDate lastDay = endUtc.minusNanos(1).atOffset(ZoneOffset.UTC)
                .atZoneSameInstant(BUSINESS_ZONE).toLocalDate();
        for (LocalDate day = firstDay; !day.isAfter(lastDay); day = day.plusDays(1)) {
            ZonedDateTime dayStart = day.atStartOfDay(BUSINESS_ZONE);
            ZonedDateTime dayEnd = day.plusDays(1).atStartOfDay(BUSINESS_ZONE);
            LocalDateTime dayStartUtc = dayStart.withZoneSameInstant(ZoneOffset.UTC)
                    .toLocalDateTime();
            LocalDateTime dayEndUtc = dayEnd.withZoneSameInstant(ZoneOffset.UTC)
                    .toLocalDateTime();
            LocalDateTime overlapStart = startUtc.isAfter(dayStartUtc) ? startUtc : dayStartUtc;
            LocalDateTime overlapEnd = endUtc.isBefore(dayEndUtc) ? endUtc : dayEndUtc;
            if (overlapEnd.isAfter(overlapStart)) {
                overlap.put(day, (int) Duration.between(overlapStart, overlapEnd).toMinutes());
            }
        }
        return overlap;
    }

    private static ResultRow row(String key, double baseline, double candidate, String unit) {
        double roundedBaseline = round(baseline);
        double roundedCandidate = round(candidate);
        return new ResultRow(key, roundedBaseline, roundedCandidate,
                round(roundedCandidate - roundedBaseline), unit);
    }

    private static double clampRatio(double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }

    private static double round(double value) {
        return Math.round(value * 1_000_000.0) / 1_000_000.0;
    }
}
