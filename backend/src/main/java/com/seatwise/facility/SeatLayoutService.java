package com.seatwise.facility;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.seatwise.audit.AuditWriter;
import com.seatwise.common.IdempotencyService;
import com.seatwise.common.ProblemException;
import com.seatwise.common.PublicIds;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;

@Service
public class SeatLayoutService {

    public record ImageInfo(int width, int height, @JsonProperty("media_type") String mediaType) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record LayoutSeat(String id, String label, String status, Double x, Double y) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Layout(long version, ImageInfo image, List<LayoutSeat> seats) {
    }

    public record SeatInput(String id, String label, Double x, Double y) {
    }

    public record SaveRequest(Long version, String reason, List<SeatInput> seats) {
    }

    public record Image(byte[] bytes, ImageInfo info) {
    }

    private static final String OP = "SAVE_SEAT_LAYOUT";
    private static final int MAX_IMAGE_BYTES = 10 * 1024 * 1024;
    private static final long MAX_PIXELS = 20_000_000;
    private final JdbcTemplate jdbc;
    private final AuditWriter audit;
    private final IdempotencyService idempotency;
    private final ObjectMapper mapper;

    public SeatLayoutService(
            JdbcTemplate jdbc, AuditWriter audit, IdempotencyService idempotency, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.idempotency = idempotency;
        this.mapper = mapper;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Layout get(String zoneId) {
        return readLayout(zoneId, false);
    }

    private Layout readLayout(String zoneId, boolean lock) {
        String suffix = lock ? " FOR UPDATE" : "";
        List<Layout> rows = jdbc.query("""
                SELECT layout_version, layout_width, layout_height, layout_media_type
                FROM zone WHERE id = ?
                """ + suffix, (rs, row) -> new Layout(rs.getLong(1), rs.getString(4) == null ? null
                        : new ImageInfo(rs.getInt(2), rs.getInt(3), rs.getString(4)), List.of()), zoneId);
        if (rows.isEmpty()) {
            throw new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND", "区域不存在");
        }
        Layout zone = rows.getFirst();
        List<LayoutSeat> seats = jdbc.query("""
                SELECT id, label, status, layout_x, layout_y FROM seat WHERE zone_id = ? ORDER BY id
                """ + suffix, (rs, row) -> new LayoutSeat(PublicIds.seat(rs.getLong(1)), rs.getString(2),
                        rs.getString(3), rs.getObject(4, Double.class), rs.getObject(5, Double.class)), zoneId);
        return new Layout(zone.version(), zone.image(), seats);
    }

    public Image image(String zoneId, long version) {
        List<Image> rows = jdbc.query("""
                SELECT layout_image, layout_width, layout_height, layout_media_type, layout_version
                FROM zone WHERE id = ?
                """, (rs, n) -> {
                    if (rs.getLong(5) != version) {
                        throw conflict();
                    }
                    return new Image(rs.getBytes(1),
                            new ImageInfo(rs.getInt(2), rs.getInt(3), rs.getString(4)));
                }, zoneId);
        if (rows.isEmpty() || rows.getFirst().bytes() == null) {
            throw new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND", "区域尚无平面图");
        }
        return rows.getFirst();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ResponseEntity<Layout> save(
            String zoneId, String json, MultipartFile file, String key, String actor) {
        try {
            UUID.fromString(key);
        } catch (IllegalArgumentException exception) {
            throw validation("Idempotency-Key 必须是 UUID");
        }
        if (json.length() > 4 * 1024 * 1024) {
            throw validation("布局数据过大");
        }
        SaveRequest request;
        try {
            request = mapper.readValue(json, SaveRequest.class);
        } catch (RuntimeException exception) {
            throw validation("布局不是合法的 JSON");
        }
        if (request == null || request.version() == null || request.version() < 0
                || request.seats() == null || request.reason() == null
                || request.reason().isBlank() || request.reason().strip().length() > 500) {
            throw validation("版本、完整座位列表及维护理由（1–500 字符）必填");
        }
        Image uploaded = file == null ? null : validateImage(file);
        String digest = uploaded == null ? "unchanged" : digest(uploaded.bytes());
        IdempotencyService.Replay replay = idempotency.claimClientKey(
                key, actor, OP, zoneId, json, digest).orElse(null);
        if (replay != null) {
            return ResponseEntity.status(replay.responseStatus()).header("Idempotent-Replay", "true")
                    .body(mapper.readValue(replay.responseBody(), Layout.class));
        }
        // Match booking's seat -> zone lock order; point-lock by primary key so concurrent writers
        // do not hold secondary-index locks while waiting on a seat row.
        jdbc.queryForList("SELECT id FROM seat WHERE zone_id = ? ORDER BY id", Long.class, zoneId)
                .forEach(id -> jdbc.queryForObject("SELECT id FROM seat WHERE id = ? FOR UPDATE", Long.class, id));
        List<Long> versions = jdbc.query("SELECT layout_version FROM zone WHERE id = ? FOR UPDATE",
                (rs, row) -> rs.getLong(1), zoneId);
        if (versions.isEmpty()) {
            throw new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND", "区域不存在");
        }
        if (versions.getFirst().longValue() != request.version()) {
            throw conflict();
        }
        Layout before = readLayout(zoneId, true);
        validateSeats(before, request.seats(), uploaded != null || before.image() != null);
        String businessKey = "layout:" + zoneId;
        idempotency.claimBusinessResult(businessKey, OP, request.version().toString());
        try {
            // Temporaries allow atomic name swaps without violating the per-zone unique index.
            Set<String> reserved = new HashSet<>();
            before.seats().forEach(seat -> reserved.add(seat.label().toLowerCase(Locale.ROOT)));
            request.seats().forEach(seat -> reserved.add(seat.label().strip().toLowerCase(Locale.ROOT)));
            for (LayoutSeat seat : before.seats()) {
                String temporary;
                do {
                    temporary = "~" + UUID.randomUUID().toString().replace("-", "").substring(0, 31);
                } while (!reserved.add(temporary));
                jdbc.update("UPDATE seat SET label = ? WHERE id = ?", temporary, PublicIds.parseSeat(seat.id()));
            }
            for (SeatInput seat : request.seats()) {
                if (seat.id() == null) {
                    jdbc.update("""
                            INSERT INTO seat (zone_id, label, status, layout_x, layout_y)
                            VALUES (?, ?, 'ACTIVE', ?, ?)
                            """, zoneId, seat.label().strip(), seat.x(), seat.y());
                } else {
                    jdbc.update("UPDATE seat SET label = ?, layout_x = ?, layout_y = ? WHERE id = ?",
                            seat.label().strip(), seat.x(), seat.y(), PublicIds.parseSeat(seat.id()));
                }
            }
        } catch (DuplicateKeyException exception) {
            throw validation("本区域内座位名称重复，请更换名称");
        }
        if (uploaded != null) {
            jdbc.update("""
                    UPDATE zone SET layout_image = ?, layout_media_type = ?, layout_width = ?, layout_height = ?
                    WHERE id = ?
                    """, uploaded.bytes(), uploaded.info().mediaType(), uploaded.info().width(),
                    uploaded.info().height(), zoneId);
        }
        jdbc.update("UPDATE zone SET layout_version = layout_version + 1 WHERE id = ?", zoneId);
        Layout after = readLayout(zoneId, true);
        audit.record(actor, OP, "ZONE", zoneId, request.reason().strip(), Map.of(
                "before", before, "after", after, "image_replaced", uploaded != null, "image_digest", digest));
        idempotency.recordClientKey(key, businessKey, OP, request.version().toString(), zoneId);
        idempotency.saveResponse(key, 200, mapper.writeValueAsString(after));
        return ResponseEntity.ok(after);
    }

    private static void validateSeats(Layout before, List<SeatInput> seats, boolean hasImage) {
        Set<String> expected = new HashSet<>();
        before.seats().forEach(seat -> expected.add(seat.id()));
        Set<String> actual = new HashSet<>();
        Set<String> labels = new HashSet<>();
        for (SeatInput seat : seats) {
            if (seat == null || seat.label() == null || seat.label().isBlank()
                    || seat.label().strip().length() > 32
                    || !labels.add(seat.label().strip().toLowerCase(Locale.ROOT))) {
                throw validation("座位名称须为 1–32 字符且本区域内唯一");
            }
            if (seat.id() != null && (!expected.contains(seat.id()) || !actual.add(seat.id()))) {
                throw validation("座位 ID 重复、不存在或属于其他区域");
            }
            if ((seat.x() == null) != (seat.y() == null)
                    || seat.x() != null && (!hasImage || !coordinate(seat.x()) || !coordinate(seat.y()))) {
                throw validation("定位须在底图内，x/y 必须同时为空或为 0–1 的有限数值");
            }
        }
        if (!actual.equals(expected)) {
            throw validation("必须保留全部已有座位；请使用移除标点或停用，不可删除");
        }
    }

    private static boolean coordinate(double value) {
        return Double.isFinite(value) && value >= 0 && value <= 1;
    }

    static Image validateImage(MultipartFile file) {
        if (file.isEmpty() || file.getSize() > MAX_IMAGE_BYTES) {
            throw validation("平面图不能为空且不得超过 10 MiB");
        }
        ImageReader reader = null;
        try {
            byte[] bytes = file.getBytes();
            try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
                var readers = ImageIO.getImageReaders(input);
                if (!readers.hasNext()) {
                    throw validation("图片内容无效，仅支持 PNG、JPEG、WebP");
                }
                reader = readers.next();
                String media = switch (reader.getFormatName().toLowerCase(Locale.ROOT)) {
                    case "png" -> "image/png";
                    case "jpeg", "jpg" -> "image/jpeg";
                    case "webp" -> "image/webp";
                    default -> throw validation("仅支持 PNG、JPEG、WebP 图片");
                };
                validateContainer(bytes, media);
                reader.setInput(input);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width < 1 || height < 1 || (long) width * height > MAX_PIXELS) {
                    throw validation("图片不得超过 2000 万像素");
                }
                reader.addIIOReadWarningListener((source, warning) -> {
                    throw validation("图片损坏，请重新导出后上传");
                });
                BufferedImage decoded = reader.read(0);
                if (decoded == null) {
                    throw validation("图片无法解码");
                }
                decoded.flush();
                return new Image(bytes, new ImageInfo(width, height, media));
            }
        } catch (IOException | IllegalArgumentException exception) {
            throw validation("图片损坏或无法读取，请重新导出后上传");
        } finally {
            if (reader != null) {
                reader.dispose();
            }
        }
    }

    private static void validateContainer(byte[] bytes, String media) {
        if (media.equals("image/png")) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            int offset = 8;
            while (offset <= bytes.length - 12) {
                int length = buffer.getInt(offset);
                if (length < 0 || (long) offset + length + 12 > bytes.length) {
                    break;
                }
                CRC32 crc = new CRC32();
                crc.update(bytes, offset + 4, length + 4);
                if (crc.getValue() != Integer.toUnsignedLong(buffer.getInt(offset + length + 8))) {
                    break;
                }
                boolean end = buffer.getInt(offset + 4) == 0x49454e44;
                offset += length + 12;
                if (end) {
                    if (length == 0 && offset == bytes.length) {
                        return;
                    }
                    break;
                }
            }
        } else if (media.equals("image/jpeg")) {
            if (bytes.length >= 4 && bytes[bytes.length - 2] == (byte) 0xff
                    && bytes[bytes.length - 1] == (byte) 0xd9) {
                return;
            }
        } else if (bytes.length >= 12 && Integer.toUnsignedLong(ByteBuffer.wrap(bytes)
                .order(ByteOrder.LITTLE_ENDIAN).getInt(4)) == bytes.length - 8L) {
            return;
        }
        throw validation("图片损坏或不完整，请重新导出后上传");
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static ProblemException validation(String detail) {
        return new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", detail);
    }

    private static ProblemException conflict() {
        return new ProblemException(HttpStatus.CONFLICT, "LAYOUT_CONFLICT",
                "区域座位已被其他维护操作修改，请保留当前编辑并重新加载核对；未覆盖任何修改");
    }
}
