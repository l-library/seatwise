package com.seatwise.policy;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * C3 online replay over the log table. KTH rows are demo logs; the row names are
 * intentionally kept separate from the real booking tables.
 */
@Service
public class OnlineSimulationEngine {

    private static final int SLOT_MINUTES = 30;
    private static final int BOOKING_MINUTES = 120;
    private static final double SHOW_SHARE = 0.88;
    private static final double LATE_SHARE = 0.03;
    private static final double NO_SHOW_SHARE = 0.09;
    private static final int SHOW_SLOTS = 3;

    public record ResultRow(String key, double baseline, double candidate, double delta,
            String unit, String confidence) {
    }

    public record Run(List<ResultRow> results, double coverage, boolean directionOnly,
            List<String> dataNotes, String modelVersion, int sampleCount, int events,
            int rows, int days) {
    }

    private record Metrics(double effectiveUtilization, double wasteSeatMinutes,
            double findSeatFailureRate, double rejectRate, int events) {
    }

    private final SimulationHistoryRepository history;

    public OnlineSimulationEngine(SimulationHistoryRepository history) {
        this.history = history;
    }

    public Optional<Run> simulate(LocalDate from, LocalDate to, int baselineGrace,
            int candidateGrace) {
        List<SimulationHistoryRepository.LogRow> rows = history.between(from, to);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Map<String, List<SimulationHistoryRepository.LogRow>> zones = new LinkedHashMap<>();
        Set<LocalDate> observedDates = new LinkedHashSet<>();
        Set<String> sources = new LinkedHashSet<>();
        int sampleCount = 0;
        for (SimulationHistoryRepository.LogRow row : rows) {
            zones.computeIfAbsent(row.zoneId(), ignored -> new ArrayList<>()).add(row);
            observedDates.add(row.slotStart().toLocalDate());
            sources.add(row.source());
            sampleCount += row.sampleCount();
        }
        int days = (int) ChronoUnit.DAYS.between(from, to);
        double coverage = Math.min(1.0, rows.size()
                / (double) Math.max(1, days * 48 * zones.size()));
        double completeness = Math.min(1.0, observedDates.size() / (double) Math.max(1, days));
        Metrics baseline = metrics(zones, baselineGrace);
        Metrics candidate = metrics(zones, candidateGrace);
        boolean directionOnly = days < 28 || coverage < 0.95 || completeness < 0.95
                || sampleCount < 2000 || baseline.events() < 2000;
        String confidence = directionOnly ? "LOW" : "MEDIUM";
        List<ResultRow> results = List.of(
                result("effective_utilization", baseline.effectiveUtilization(),
                        candidate.effectiveUtilization(), "ratio", confidence),
                result("waste_seat_minutes", baseline.wasteSeatMinutes(),
                        candidate.wasteSeatMinutes(), "seat_minutes", confidence),
                result("find_seat_failure_rate", baseline.findSeatFailureRate(),
                        candidate.findSeatFailureRate(), "ratio", confidence),
                result("reject_rate", baseline.rejectRate(),
                        candidate.rejectRate(), "ratio", confidence));
        List<String> notes = List.of(
                "在线 C3 演示：使用 simulation_history_log 中的 KTH 假日志重放，来源="
                        + String.join(",", sources) + "。",
                "该日志不是实际系统预约日志；KTH 只提供区域占用背景，预约/签到/爽约/到店尝试仍为合成行为层。",
                String.format(Locale.ROOT,
                        "样本：%d 行、%d 个样本、28 天内的观测日=%d；覆盖率=%.6f，事件数=%d。",
                        rows.size(), sampleCount, observedDates.size(), coverage,
                        baseline.events()),
                "在线重放采用固定假设：120 分钟预约、约 90 分钟在场、B2 爽约率 12%；"
                        + "宽限达到 60 分钟时 25% 的迟到爽约可在 60 分钟内到店；"
                        + "C3 使用 D3 expected waste 口径，不读取历史实际 waste。",
                "置信度规则预先固定：窗口不足 4 周、完整度/覆盖率 <95%、样本 <2000 或事件 <2000 时 "
                        + "direction_only=true 且为 LOW；ASSUMPTION_ONLY 最高为 MEDIUM。");
        return Optional.of(new Run(results, coverage, directionOnly, notes,
                "kth-fake-log-2026w51", sampleCount, baseline.events(), rows.size(), days));
    }

    private Metrics metrics(
            Map<String, List<SimulationHistoryRepository.LogRow>> zones, int graceMinutes) {
        boolean lateRescue = graceMinutes >= 60;
        int holdSlots = lateRescue ? 2 : 1;
        double capacitySeatMinutes = 0.0;
        double backgroundSeatMinutes = 0.0;
        double occupiedSeatMinutes = 0.0;
        double waste = 0.0;
        double requests = 0.0;
        double rejected = 0.0;
        double walkins = 0.0;
        double failures = 0.0;
        int events = 0;
        for (List<SimulationHistoryRepository.LogRow> zoneRows : zones.values()) {
            int horizon = zoneRows.size();
            double[] used = new double[horizon + SHOW_SLOTS + 3];
            double[] held = new double[horizon + holdSlots + 3];
            for (int index = 0; index < horizon; index++) {
                SimulationHistoryRepository.LogRow row = zoneRows.get(index);
                double capacity = Math.max(1.0, row.capacity());
                double background = Math.max(0.0, Math.min(capacity, row.occupied()));
                double utilization = background / capacity;
                double requestCount = Math.round(capacity * 0.10 * utilization);
                double walkinCount = Math.round(capacity * 0.03 * utilization);
                double available = Math.max(0.0,
                        capacity - background - used[index] - held[index]);
                double accepted = Math.min(requestCount, Math.floor(available));
                double failed = Math.max(0.0, walkinCount - Math.floor(available));
                requests += requestCount;
                rejected += requestCount - accepted;
                walkins += walkinCount;
                failures += failed;
                events += (int) requestCount + (int) walkinCount;

                double show = accepted * SHOW_SHARE;
                double late = accepted * LATE_SHARE;
                double trueNoShow = accepted * NO_SHOW_SHARE;
                double lateNoShow = lateRescue ? 0.0 : late;
                double heldNoShow = trueNoShow + lateNoShow;
                waste += show * (BOOKING_MINUTES - SHOW_SLOTS * SLOT_MINUTES);
                waste += heldNoShow * BOOKING_MINUTES;
                add(used, index, show, SHOW_SLOTS);
                add(held, index, heldNoShow, holdSlots);
                if (lateRescue) {
                    add(held, index, late, holdSlots);
                    addUsed(used, index + holdSlots, late, SHOW_SLOTS - 1);
                }
                capacitySeatMinutes += capacity * SLOT_MINUTES;
                backgroundSeatMinutes += background * SLOT_MINUTES;
                occupiedSeatMinutes += used[index] * SLOT_MINUTES;
            }
        }
        double utilization = capacitySeatMinutes == 0.0
                ? 0.0 : (backgroundSeatMinutes + occupiedSeatMinutes) / capacitySeatMinutes;
        return new Metrics(utilization, waste,
                walkins == 0.0 ? 0.0 : failures / walkins,
                requests == 0.0 ? 0.0 : rejected / requests, events);
    }

    private static void add(double[] values, int index, double amount) {
        add(values, index, amount, 1);
    }

    private static void add(double[] values, int index, double amount, int count) {
        for (int offset = 0; offset < count && index + offset < values.length; offset++) {
            values[index + offset] += amount;
        }
    }

    private static void addUsed(double[] values, int start, double amount, int count) {
        for (int offset = 0; offset < count && start + offset < values.length; offset++) {
            values[start + offset] += amount;
        }
    }

    private static ResultRow result(String key, double baseline, double candidate,
            String unit, String confidence) {
        return new ResultRow(key, round(baseline), round(candidate),
                round(candidate - baseline), unit, confidence);
    }

    private static double round(double value) {
        return Math.round(value * 1_000_000.0) / 1_000_000.0;
    }
}
