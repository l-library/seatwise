package com.seatwise.facility;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.seatwise.audit.AuditWriter;
import com.seatwise.booking.BookingEngineException;
import com.seatwise.common.ProblemException;
import com.seatwise.common.PublicIds;
import com.seatwise.common.Times;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

/** UC-10：区域、座位与临时闭馆的管理端写侧。 */
@Service
public class FacilityService {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");
    private static final int MAX_CSV_BYTES = 1024 * 1024;
    private static final int MAX_CSV_LINES = 10_000;

    public record ZoneView(
            String id,
            String name,
            @JsonProperty("open_from") String openFrom,
            @JsonProperty("open_to") String openTo,
            @JsonProperty("seat_total") int seatTotal,
            @JsonProperty("seat_available") int seatAvailable,
            Integer capacity,
            String status) {
    }

    public record ManagedSeatView(String id, String label, String status) {
    }

    public record SeatImportView(int imported, int skipped, List<Map<String, Object>> errors) {
    }

    public record ClosureView(String id, String from, String to, String reason) {
    }

    private record ZoneRow(String id, String name, LocalTime openFrom, LocalTime openTo,
            Integer capacity, String status) {
    }

    private final JdbcTemplate jdbc;
    private final AuditWriter auditWriter;

    public FacilityService(JdbcTemplate jdbc, AuditWriter auditWriter) {
        this.jdbc = jdbc;
        this.auditWriter = auditWriter;
    }

    @Transactional
    public ZoneView createZone(
            String name,
            Integer capacity,
            String openFrom,
            String openTo,
            String reason,
            String actor) {
        String safeName = requiredText(name, "区域名称", 100);
        String safeReason = requiredText(reason, "维护理由", 500);
        int safeCapacity = positiveCapacity(capacity);
        LocalTime from = parseClock(openFrom, "开放起点");
        LocalTime to = parseClock(openTo, "开放终点");
        requireHours(from, to);
        String id = newZoneId();
        jdbc.update("""
                INSERT INTO zone (id, name, open_from, open_to, capacity, status)
                VALUES (?, ?, ?, ?, ?, 'ACTIVE')
                """, id, safeName, from, to, safeCapacity);
        auditWriter.record(actor, "CREATE_ZONE", "ZONE", id, safeReason,
                Map.of("name", safeName, "capacity", safeCapacity,
                        "open_from", from.format(HH_MM), "open_to", to.format(HH_MM)));
        return zoneView(id);
    }

    @Transactional
    public ZoneView updateZone(
            String zoneId,
            String name,
            Integer capacity,
            String openFrom,
            String openTo,
            String status,
            String reason,
            String actor) {
        String safeReason = requiredText(reason, "维护理由", 500);
        ZoneRow current = lockZone(zoneId);
        String nextName = name == null ? current.name() : requiredText(name, "区域名称", 100);
        Integer nextCapacity = current.capacity();
        if (capacity != null) {
            nextCapacity = positiveCapacity(capacity);
        }
        LocalTime nextFrom = openFrom == null
                ? current.openFrom() : parseClock(openFrom, "开放起点");
        LocalTime nextTo = openTo == null ? current.openTo() : parseClock(openTo, "开放终点");
        requireHours(nextFrom, nextTo);
        String nextStatus = status == null ? current.status() : parseZoneStatus(status);
        if (name == null && capacity == null && openFrom == null && openTo == null && status == null) {
            throw validation("至少提交一个待修改字段");
        }
        jdbc.update("""
                UPDATE zone SET name = ?, capacity = ?, open_from = ?, open_to = ?, status = ?,
                    layout_version = layout_version + 1
                WHERE id = ?
                """, nextName, nextCapacity, nextFrom, nextTo, nextStatus, zoneId);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("before", Map.of("name", current.name(), "capacity",
                current.capacity() == null ? "" : current.capacity(),
                "open_from", current.openFrom().format(HH_MM),
                "open_to", current.openTo().format(HH_MM), "status", current.status()));
        payload.put("after", Map.of("name", nextName, "capacity",
                nextCapacity == null ? "" : nextCapacity,
                "open_from", nextFrom.format(HH_MM), "open_to", nextTo.format(HH_MM),
                "status", nextStatus));
        auditWriter.record(actor, "UPDATE_ZONE", "ZONE", zoneId, safeReason, payload);
        return zoneView(zoneId);
    }

    public List<ManagedSeatView> listSeats(String zoneId) {
        requireZone(zoneId);
        return jdbc.query("""
                SELECT id, label, status FROM seat WHERE zone_id = ? ORDER BY label, id
                """, (rs, row) -> new ManagedSeatView(
                        PublicIds.seat(rs.getLong("id")), rs.getString("label"),
                        rs.getString("status")), zoneId);
    }

    @Transactional
    public ManagedSeatView updateSeat(
            long seatId, String status, String reason, String actor) {
        String safeReason = requiredText(reason, "维护理由", 500);
        String nextStatus = switch (status == null ? "" : status) {
            case "ACTIVE", "AVAILABLE" -> "ACTIVE";
            case "DISABLED", "CLOSED" -> "DISABLED";
            case "BOOKED" -> throw validation("BOOKED 由预约状态决定，不能人工写入");
            default -> throw validation("座位状态只能是 ACTIVE 或 DISABLED");
        };
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT s.id, s.label, s.status, s.zone_id FROM seat s WHERE s.id = ? FOR UPDATE
                """, (rs, row) -> Map.<String, Object>of(
                        "id", rs.getLong("id"),
                        "label", rs.getString("label"),
                        "status", rs.getString("status"),
                        "zone_id", rs.getString("zone_id")), seatId);
        if (rows.isEmpty()) {
            throw new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND", "座位不存在");
        }
        Map<String, Object> row = rows.get(0);
        jdbc.update("UPDATE seat SET status = ? WHERE id = ?", nextStatus, seatId);
        jdbc.update("UPDATE zone SET layout_version = layout_version + 1 WHERE id = ?", row.get("zone_id"));
        auditWriter.record(actor, "UPDATE_SEAT", "SEAT", Long.toString(seatId), safeReason,
                Map.of("zone_id", row.get("zone_id"), "label", row.get("label"),
                        "before", row.get("status"), "after", nextStatus));
        return new ManagedSeatView(PublicIds.seat(seatId), (String) row.get("label"), nextStatus);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SeatImportView importSeats(String zoneId, MultipartFile file, String reason, String actor) {
        jdbc.queryForList("SELECT id FROM seat WHERE zone_id = ? ORDER BY id", Long.class, zoneId)
                .forEach(id -> jdbc.queryForObject("SELECT id FROM seat WHERE id = ? FOR UPDATE", Long.class, id));
        lockZone(zoneId);
        if (file == null || file.isEmpty()) {
            throw validation("请上传包含 label 列的 CSV 文件");
        }
        if (file.getSize() > MAX_CSV_BYTES) {
            throw validation("CSV 文件不能超过 1 MiB");
        }
        String safeReason = requiredText(reason, "导入理由", 500);
        Set<String> existing = new HashSet<>();
        jdbc.query("SELECT label FROM seat WHERE zone_id = ?",
                rs -> {
                    existing.add(rs.getString(1).toLowerCase(Locale.ROOT));
                }, zoneId);
        List<Map<String, Object>> errors = new ArrayList<>();
        int imported = 0;
        int skipped = 0;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(file.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            int lineNumber = 0;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                if (lineNumber > MAX_CSV_LINES) {
                    throw validation("CSV 行数不能超过 " + MAX_CSV_LINES);
                }
                String label = csvLabel(line);
                if (lineNumber == 1 && "label".equalsIgnoreCase(label)) {
                    continue;
                }
                String failure = null;
                if (label.isEmpty()) {
                    failure = "座位标签为空";
                } else if (label.length() > 32) {
                    failure = "座位标签不能超过 32 个字符";
                } else if (!existing.add(label.toLowerCase(Locale.ROOT))) {
                    failure = "重复座位号";
                }
                if (failure != null) {
                    skipped++;
                    errors.add(Map.of("line", lineNumber, "message", failure));
                    continue;
                }
                jdbc.update("INSERT INTO seat (zone_id, label, status) VALUES (?, ?, 'ACTIVE')",
                        zoneId, label);
                imported++;
            }
        } catch (IOException ex) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "CSV 文件读取失败");
        }
        if (imported > 0) {
            jdbc.update("UPDATE zone SET layout_version = layout_version + 1 WHERE id = ?", zoneId);
        }
        auditWriter.record(actor, "IMPORT_SEATS", "ZONE", zoneId, safeReason,
                Map.of("imported", imported, "skipped", skipped));
        return new SeatImportView(imported, skipped, List.copyOf(errors));
    }

    @Transactional
    public ClosureView createClosure(
            String zoneId, OffsetDateTime from, OffsetDateTime to, String reason, String actor) {
        requireZone(zoneId);
        if (from == null || to == null || !from.isBefore(to)) {
            throw validation("闭馆起止时间必填且终点必须晚于起点");
        }
        String safeReason = requiredText(reason, "闭馆理由", 500);
        LocalDateTime fromUtc = from.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        LocalDateTime toUtc = to.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        Integer overlappingBookings = jdbc.queryForObject("""
                SELECT COUNT(*) FROM booking b JOIN seat s ON s.id = b.seat_id
                WHERE s.zone_id = ? AND b.state IN ('PENDING_CHECKIN', 'IN_USE', 'AWAY')
                  AND b.slot_start < ? AND b.slot_end > ?
                """, Integer.class, zoneId, toUtc, fromUtc);
        if (overlappingBookings != null && overlappingBookings > 0) {
            throw new BookingEngineException("RULE_VIOLATION", "闭馆区间与已有预约冲突",
                    Map.of("violations", List.of(Map.of(
                            "code", "CLOSURE_CONFLICT",
                            "message", "请先调整或释放该时段的预约"))));
        }
        Integer overlappingClosures = jdbc.queryForObject("""
                SELECT COUNT(*) FROM zone_closure
                WHERE zone_id = ? AND from_at < ? AND to_at > ?
                """, Integer.class, zoneId, toUtc, fromUtc);
        if (overlappingClosures != null && overlappingClosures > 0) {
            throw new BookingEngineException("RULE_VIOLATION", "闭馆区间与已有闭馆记录重叠",
                    Map.of("violations", List.of(Map.of(
                            "code", "CLOSURE_OVERLAPS",
                            "message", "请选择不重叠的闭馆区间"))));
        }
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO zone_closure (zone_id, from_at, to_at, reason, created_by)
                    VALUES (?, ?, ?, ?, ?)
                    """, java.sql.Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, zoneId);
            statement.setObject(2, fromUtc);
            statement.setObject(3, toUtc);
            statement.setString(4, safeReason);
            statement.setString(5, actor);
            return statement;
        }, keyHolder);
        java.util.Map<String, Object> keys = keyHolder.getKeys();
        Object generated = keys == null ? null : keys.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase("id"))
                .map(java.util.Map.Entry::getValue)
                .findFirst()
                .orElse(keys.size() == 1 ? keys.values().iterator().next() : null);
        Long id = generated instanceof Number number ? number.longValue() : null;
        if (id == null) {
            throw new IllegalStateException("closure id missing");
        }
        auditWriter.record(actor, "CREATE_ZONE_CLOSURE", "ZONE", zoneId, safeReason,
                Map.of("from", Times.utc(fromUtc), "to", Times.utc(toUtc)));
        return new ClosureView("cl_" + id, Times.utc(fromUtc), Times.utc(toUtc), safeReason);
    }

    private ZoneView zoneView(String zoneId) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        List<ZoneView> zones = jdbc.query("""
                SELECT z.id, z.name, z.open_from, z.open_to, z.capacity, z.status,
                       COUNT(CASE WHEN s.status = 'ACTIVE' THEN 1 END) AS seat_total,
                       SUM(CASE WHEN s.status = 'ACTIVE' AND NOT EXISTS (
                           SELECT 1 FROM booking b
                           WHERE b.seat_id = s.id AND b.state IN ('PENDING_CHECKIN', 'IN_USE', 'AWAY')
                             AND b.slot_start <= ? AND b.slot_end > ?
                       ) THEN 1 ELSE 0 END) AS seat_available
                FROM zone z LEFT JOIN seat s ON s.zone_id = z.id
                WHERE z.id = ? GROUP BY z.id, z.name, z.open_from, z.open_to, z.capacity, z.status
                """, (rs, row) -> new ZoneView(
                        rs.getString("id"),
                        rs.getString("name"),
                        rs.getTime("open_from").toLocalTime().format(HH_MM),
                        rs.getTime("open_to").toLocalTime().format(HH_MM),
                        rs.getInt("seat_total"),
                        rs.getInt("seat_available"),
                        rs.getObject("capacity", Integer.class),
                        rs.getString("status")), now, now, zoneId);
        if (zones.isEmpty()) {
            throw new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND", "区域不存在");
        }
        return zones.get(0);
    }

    private ZoneRow lockZone(String zoneId) {
        List<ZoneRow> zones = jdbc.query("""
                SELECT id, name, open_from, open_to, capacity, status
                FROM zone WHERE id = ? FOR UPDATE
                """, (rs, row) -> new ZoneRow(
                        rs.getString("id"), rs.getString("name"),
                        rs.getTime("open_from").toLocalTime(),
                        rs.getTime("open_to").toLocalTime(),
                        rs.getObject("capacity", Integer.class), rs.getString("status")), zoneId);
        if (zones.isEmpty()) {
            throw new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND", "区域不存在");
        }
        return zones.get(0);
    }

    private void requireZone(String zoneId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM zone WHERE id = ?", Integer.class, zoneId);
        if (count == null || count == 0) {
            throw new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND", "区域不存在");
        }
    }

    private static String newZoneId() {
        return "zn_" + java.util.HexFormat.of().formatHex(randomBytes());
    }

    private static byte[] randomBytes() {
        byte[] bytes = new byte[4];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static int positiveCapacity(Integer capacity) {
        if (capacity == null || capacity < 1) {
            throw validation("容量须为正整数");
        }
        return capacity;
    }

    private static LocalTime parseClock(String value, String label) {
        if (value == null || !value.matches("(?:[01]\\d|2[0-3]):[0-5]\\d")) {
            throw validation(label + "格式应为 HH:mm");
        }
        try {
            return LocalTime.parse(value, HH_MM);
        } catch (DateTimeParseException ex) {
            throw validation(label + "格式应为 HH:mm");
        }
    }

    private static void requireHours(LocalTime from, LocalTime to) {
        if (!from.isBefore(to)) {
            throw validation("开放起点必须早于开放终点，且仅支持同一上海日");
        }
    }

    private static String parseZoneStatus(String value) {
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        if (!"ACTIVE".equals(normalized) && !"CLOSED".equals(normalized)) {
            throw validation("区域状态只能是 ACTIVE 或 CLOSED");
        }
        return normalized;
    }

    private static String requiredText(String value, String label, int maxLength) {
        if (value == null || value.isBlank()) {
            throw validation(label + "不能为空");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw validation(label + "不能超过 " + maxLength + " 个字符");
        }
        return trimmed;
    }

    private static String csvLabel(String line) {
        String value = line;
        if (value.startsWith("\uFEFF")) {
            value = value.substring(1);
        }
        value = value.trim();
        if (value.startsWith("\"")) {
            int end = value.indexOf('"', 1);
            return end > 0 ? value.substring(1, end).trim() : value.substring(1).trim();
        }
        int comma = value.indexOf(',');
        return (comma >= 0 ? value.substring(0, comma) : value).trim();
    }

    private static ProblemException validation(String message) {
        return new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", message);
    }
}
