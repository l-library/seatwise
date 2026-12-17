package com.seatwise.insight;

import com.seatwise.common.ProblemException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** 看板与报表：口径见 SRS 7.4.4 / BG1–BG5，数据只来自物化汇总表。 */
@Service
public class InsightService {

    public record ReportView(String reportKey, LocalDate from, LocalDate to, String groupBy,
            List<String> columns, List<Map<String, Object>> rows) {
    }

    public static final Map<String, String> COLUMN_LABELS = Map.ofEntries(
            Map.entry("date", "日期"), Map.entry("zone_id", "区域"),
            Map.entry("booked_minutes", "预约时长（座·分钟）"),
            Map.entry("used_minutes", "实际使用（座·分钟）"),
            Map.entry("capacity_minutes", "开放容量（座·分钟）"),
            Map.entry("utilization", "利用率"), Map.entry("no_show_minutes", "爽约预约时长（座·分钟）"),
            Map.entry("cancelled_minutes", "取消预约时长（座·分钟）"),
            Map.entry("waste_seat_minutes", "空置损失（座·分钟）"), Map.entry("violation_count", "违规次数"));
    private static final String METRIC_VERSION = "m2";
    private static final int DEFAULT_DAYS = 7;
    private static final Set<String> REPORT_KEYS = Set.of("utilization", "waste", "violation");

    private final InsightRepository repository;

    public InsightService(InsightRepository repository) {
        this.repository = repository;
    }

    public Map<String, Object> overview(String zoneId, LocalDate fromParam, LocalDate toParam) {
        LocalDate to = toParam == null ? LocalDate.now(ZoneOffset.UTC) : toParam;
        LocalDate from = fromParam == null ? to.minusDays(DEFAULT_DAYS) : fromParam;
        long days = daysOf(from, to);

        List<InsightRepository.SummaryRow> rows = repository.summary(from, to, zoneId);
        long capacityMinutes = repository.capacities(zoneId).stream()
                .mapToLong(capacity -> capacity.activeSeats() * capacity.openMinutes() * days)
                .sum();
        long usedMinutes = rows.stream().mapToLong(InsightRepository.SummaryRow::usedMinutes).sum();
        long wasteMinutes = rows.stream()
                .mapToLong(InsightRepository.SummaryRow::wasteMinutes).sum();
        double coverage = coverage(rows, days);

        Map<String, Long> usedByZone = rows.stream().collect(Collectors.groupingBy(
                InsightRepository.SummaryRow::zoneId,
                TreeMap::new,
                Collectors.summingLong(InsightRepository.SummaryRow::usedMinutes)));
        List<Double> utilizationByZone = repository.capacities(zoneId).stream()
                .filter(capacity -> capacity.activeSeats() * capacity.openMinutes() > 0)
                .map(capacity -> ratio(usedByZone.getOrDefault(capacity.zoneId(), 0L),
                        capacity.activeSeats() * capacity.openMinutes() * days)).toList();

        List<Map<String, Object>> metrics = new ArrayList<>();
        if (!rows.isEmpty()) {
            metrics.add(metric("effective_utilization",
                    ratio(usedMinutes, capacityMinutes), "ratio", coverage));
            metrics.add(metric("waste_seat_minutes", wasteMinutes, "seat_minutes", coverage));
        }
        if (!rows.isEmpty() && utilizationByZone.size() > 1) {
            double max = utilizationByZone.stream().mapToDouble(Double::doubleValue).max().orElse(0);
            double min = utilizationByZone.stream().mapToDouble(Double::doubleValue).min().orElse(0);
            metrics.add(metric("floor_imbalance", round(max - min, 3), "ratio", coverage));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("window", Map.of("from", from.toString(), "to", to.toString()));
        body.put("metric_version", METRIC_VERSION);
        body.put("metrics", metrics);
        return body;
    }

    public ReportView report(String reportKey, LocalDate fromParam, LocalDate toParam,
            String zoneId, String groupBy) {
        String key = reportKey == null ? "" : reportKey.toLowerCase();
        if (!REPORT_KEYS.contains(key)) {
            throw new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND", "未知报表：" + reportKey);
        }
        LocalDate to = toParam == null ? LocalDate.now(ZoneOffset.UTC) : toParam;
        LocalDate from = fromParam == null ? to.minusDays(DEFAULT_DAYS) : fromParam;
        long days = daysOf(from, to);

        List<InsightRepository.SummaryRow> rows = repository.summary(from, to, zoneId);
        Map<String, Long> seatsByZone = repository.capacities(zoneId).stream()
                .collect(Collectors.toMap(InsightRepository.ZoneCapacity::zoneId,
                        capacity -> capacity.activeSeats() * capacity.openMinutes()));
        String grouping = "zone".equalsIgnoreCase(groupBy) ? "zone" : "day";

        List<Map<String, Object>> output = new ArrayList<>();
        if ("zone".equals(grouping)) {
            Map<String, long[]> totals = new TreeMap<>();
            for (InsightRepository.SummaryRow row : rows) {
                long[] values = totals.computeIfAbsent(row.zoneId(), ignored -> new long[6]);
                values[0] += row.bookedMinutes();
                values[1] += row.usedMinutes();
                values[2] += row.noShowMinutes();
                values[3] += row.cancelledMinutes();
                values[4] += row.violationCount();
                values[5] += row.wasteMinutes();
            }
            totals.forEach((zone, values) -> output.add(reportRow(key, null, zone, values,
                    seatsByZone.getOrDefault(zone, 0L) * days)));
        } else {
            for (InsightRepository.SummaryRow row : rows) {
                long[] values = {row.bookedMinutes(), row.usedMinutes(), row.noShowMinutes(),
                        row.cancelledMinutes(), row.violationCount(), row.wasteMinutes()};
                output.add(reportRow(key, row.day(), row.zoneId(), values,
                        seatsByZone.getOrDefault(row.zoneId(), 0L)));
            }
        }

        List<String> columns = new ArrayList<>();
        if ("day".equals(grouping)) {
            columns.add("date");
        }
        columns.add("zone_id");
        columns.addAll(extraColumns(key));
        return new ReportView(key, from, to, grouping, columns, output);
    }

    private static Map<String, Object> reportRow(String key, LocalDate day, String zoneId,
            long[] values, long capacityMinutes) {
        Map<String, Object> row = new LinkedHashMap<>();
        if (day != null) {
            row.put("date", day.toString());
        }
        row.put("zone_id", zoneId);
        switch (key) {
            case "utilization" -> {
                row.put("booked_minutes", values[0]);
                row.put("used_minutes", values[1]);
                row.put("capacity_minutes", capacityMinutes);
                row.put("utilization", ratio(values[1], capacityMinutes));
            }
            case "waste" -> {
                row.put("no_show_minutes", values[2]);
                row.put("cancelled_minutes", values[3]);
                row.put("waste_seat_minutes", values[5]);
            }
            default -> row.put("violation_count", values[4]);
        }
        return row;
    }

    private static List<String> extraColumns(String key) {
        return switch (key) {
            case "utilization" -> List.of("booked_minutes", "used_minutes",
                    "capacity_minutes", "utilization");
            case "waste" -> List.of("no_show_minutes", "cancelled_minutes", "waste_seat_minutes");
            default -> List.of("violation_count");
        };
    }

    private static Map<String, Object> metric(String key, double value, String unit,
            double coverage) {
        Map<String, Object> metric = new LinkedHashMap<>();
        metric.put("key", key);
        metric.put("value", value);
        metric.put("unit", unit);
        metric.put("coverage", coverage);
        return metric;
    }

    private static double coverage(List<InsightRepository.SummaryRow> rows, long days) {
        long daysWithData = rows.stream()
                .map(InsightRepository.SummaryRow::day)
                .distinct()
                .count();
        return round((double) daysWithData / days, 2);
    }

    private static long daysOf(LocalDate from, LocalDate to) {
        if (!from.isBefore(to)) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "from 必须早于 to",
                    Map.of("errors", List.of(Map.of("field", "from",
                            "message", "from 必须早于 to"))));
        }
        return Math.max(1, ChronoUnit.DAYS.between(from, to));
    }

    private static double ratio(long numerator, long denominator) {
        return denominator <= 0 ? 0d : round((double) numerator / denominator, 3);
    }

    private static double round(double value, int scale) {
        double factor = Math.pow(10, scale);
        return Math.round(value * factor) / factor;
    }
}
