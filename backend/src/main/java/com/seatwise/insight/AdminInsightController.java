package com.seatwise.insight;

import com.seatwise.common.Auth;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** UC-11：运营看板与三类报表（JSON / CSV）。 */
@RestController
@RequestMapping("/api/v1/admin")
public class AdminInsightController {

    private final InsightService service;

    public AdminInsightController(InsightService service) {
        this.service = service;
    }

    @GetMapping("/overview")
    public Map<String, Object> overview(
            @RequestParam(name = "zone_id", required = false) String zoneId,
            @RequestParam(required = false) LocalDate from,
            @RequestParam(required = false) LocalDate to,
            HttpServletRequest request) {
        Auth.requireRole(request, Auth.Role.ADMIN);
        return service.overview(zoneId, from, to);
    }

    @GetMapping("/reports/{reportKey}")
    public ResponseEntity<Object> report(
            @PathVariable String reportKey,
            @RequestParam(required = false) LocalDate from,
            @RequestParam(required = false) LocalDate to,
            @RequestParam(name = "zone_id", required = false) String zoneId,
            @RequestParam(name = "group_by", required = false) String groupBy,
            @RequestParam(defaultValue = "json") String format,
            HttpServletRequest request) {
        Auth.requireRole(request, Auth.Role.ADMIN);
        InsightService.ReportView view = service.report(reportKey, from, to, zoneId, groupBy);
        if ("csv".equalsIgnoreCase(format)) {
            var localized = view.rows().stream().map(row -> {
                Map<String, Object> cells = new LinkedHashMap<>();
                row.forEach((key, value) -> cells.put(InsightService.COLUMN_LABELS.getOrDefault(key, key),
                        "utilization".equals(key) && value instanceof Number number
                                ? String.format(java.util.Locale.ROOT, "%.1f%%", number.doubleValue() * 100)
                                : value));
                return cells;
            }).toList();
            String csv = CsvWriter.write(view.columns().stream()
                    .map(key -> InsightService.COLUMN_LABELS.getOrDefault(key, key)).toList(), localized);
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                            "attachment; filename=\"" + view.reportKey() + ".csv\"")
                    .header("X-Row-Count", String.valueOf(view.rows().size()))
                    .header("X-Generated-At", OffsetDateTime.now(ZoneOffset.UTC).toString())
                    .body(csv);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("report_key", view.reportKey());
        body.put("window", Map.of("from", view.from().toString(), "to", view.to().toString()));
        body.put("group_by", view.groupBy());
        body.put("column_labels", InsightService.COLUMN_LABELS);
        body.put("rows", view.rows());
        return ResponseEntity.ok(body);
    }
}
