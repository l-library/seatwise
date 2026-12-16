package com.seatwise.facility;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.UUID;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:seat-layout-http;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SeatLayoutHttpTest {

    private static final String ADMIN = "Bearer ADMIN:layout-admin";
    private static final String STUDENT = "Bearer STUDENT:layout-student";
    private static final String SEATS = """
            [{"id":"st_8101","label":"A-01"},{"id":"st_8102","label":"A-02"}]
            """;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM audit");
        jdbc.update("DELETE FROM booking_event");
        jdbc.update("DELETE FROM idempotency_lock");
        jdbc.update("DELETE FROM idempotency");
        jdbc.update("DELETE FROM booking");
        jdbc.update("DELETE FROM seat");
        jdbc.update("DELETE FROM zone");
        jdbc.update("INSERT INTO zone (id, name, open_from, open_to, capacity) "
                + "VALUES ('layout', 'Layout', '08:00', '22:00', 1)");
        jdbc.update("INSERT INTO seat (id, zone_id, label, status) VALUES (8101, 'layout', 'A-01', 'ACTIVE')");
        jdbc.update("INSERT INTO seat (id, zone_id, label, status) VALUES (8102, 'layout', 'A-02', 'DISABLED')");
    }

    @Test
    void onlyAdminCanSaveAndOnlyAuthenticatedUsersCanRead() throws Exception {
        mvc.perform(get("/api/v1/zones/layout/layout")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/zones/layout/layout").header("Authorization", STUDENT))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(0))
                .andExpect(jsonPath("$.image").doesNotExist()).andExpect(jsonPath("$.seats.length()").value(2));
        mvc.perform(multipart("/api/v1/admin/zones/layout/layout").param("layout", body(0, SEATS))
                        .header("Authorization", STUDENT).header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isForbidden());
        assertEquals(0, version());
    }

    @Test
    void atomicUploadRenameSwapNewSeatAndRetryPreserveIdentityBookingsAndQuota() throws Exception {
        jdbc.update("""
                INSERT INTO booking (user_id, seat_id, slot_start, slot_end, state, policy_version,
                    grace_period_minutes, check_in_deadline)
                VALUES ('layout-student', 8101, '2030-02-01 03:00:00', '2030-02-01 04:00:00',
                    'PENDING_CHECKIN', 1, 15, '2030-02-01 03:15:00')
                """);
        String edited = """
                [{"id":"st_8101","label":"A-02","x":0,"y":1},
                 {"id":"st_8102","label":"A-01","x":0.5,"y":0.5},{"label":"A-03"}]
                """;
        byte[] png = encodedImage("png");
        String key = UUID.randomUUID().toString();
        String response = save(body(0, edited), png, key).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1)).andExpect(jsonPath("$.image.width").value(40))
                .andExpect(jsonPath("$.image.media_type").value("image/png"))
                .andExpect(jsonPath("$.seats[0].id").value("st_8101"))
                .andExpect(jsonPath("$.seats[0].label").value("A-02"))
                .andExpect(jsonPath("$.seats[1].status").value("DISABLED"))
                .andExpect(jsonPath("$.seats[2].status").value("ACTIVE"))
                .andReturn().getResponse().getContentAsString();
        byte[] stored = mvc.perform(get("/api/v1/zones/layout/layout/image").param("version", "1")
                        .header("Authorization", STUDENT)).andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "image/png"))
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andReturn().getResponse().getContentAsByteArray();
        assertArrayEquals(png, stored);
        mvc.perform(get("/api/v1/bookings").header("Authorization", STUDENT))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].seat.label").value("A-02"));
        assertEquals(8101L, jdbc.queryForObject("SELECT seat_id FROM booking", Long.class));
        assertEquals("PENDING_CHECKIN", jdbc.queryForObject("SELECT state FROM booking", String.class));
        assertEquals(1, jdbc.queryForObject("SELECT capacity FROM zone WHERE id = 'layout'", Integer.class));
        String audit = jdbc.queryForObject("SELECT payload FROM audit WHERE action = 'SAVE_SEAT_LAYOUT'", String.class);
        assertTrue(audit.contains("before") && audit.contains("after") && audit.contains("A-02"));

        // A later maintenance write must not change the saved response of an earlier retry.
        mvc.perform(patch("/api/v1/admin/seats/st_8101").header("Authorization", ADMIN)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"DISABLED\",\"reason\":\"维修\"}"))
                .andExpect(status().isOk());
        String replay = save(body(0, edited), png, key).andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replay", "true"))
                .andReturn().getResponse().getContentAsString();
        assertEquals(response, replay);
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM seat", Integer.class));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit WHERE action = 'SAVE_SEAT_LAYOUT'", Integer.class));
        save(body(0, edited).replace("维护布局", "不同理由"), png, key).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/zones/layout/layout/image").param("version", "1")
                        .header("Authorization", STUDENT))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LAYOUT_CONFLICT"));
    }

    @Test
    void moveUnplaceAndReplaceKeepBytesAndCoordinatesUntilExplicitSave() throws Exception {
        String positioned = SEATS.replace("\"A-01\"", "\"A-01\",\"x\":0.25,\"y\":0.75");
        save(body(0, positioned), encodedImage("png"), UUID.randomUUID().toString()).andExpect(status().isOk());
        save(body(1, positioned), encodedImage("jpeg"), UUID.randomUUID().toString())
                .andExpect(status().isOk()).andExpect(jsonPath("$.image.media_type").value("image/jpeg"))
                .andExpect(jsonPath("$.seats[0].x").value(0.25)).andExpect(jsonPath("$.seats[0].y").value(0.75));
        save(body(2, SEATS), null, UUID.randomUUID().toString()).andExpect(status().isOk())
                .andExpect(jsonPath("$.image.media_type").value("image/jpeg"))
                .andExpect(jsonPath("$.seats[0].x").doesNotExist());
        assertEquals(3, version());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM seat", Integer.class));
    }

    @Test
    void legacyImportAndZoneOrSeatMaintenanceInvalidateOpenEditor() throws Exception {
        mvc.perform(multipart("/api/v1/admin/zones/layout/seats/import")
                        .file(new MockMultipartFile("file", "seats.csv", "text/csv", "label\nA-03\n".getBytes()))
                        .param("reason", "导入").header("Authorization", ADMIN)).andExpect(status().isOk());
        assertEquals(1, version());
        save(body(0, SEATS), encodedImage("png"), UUID.randomUUID().toString())
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LAYOUT_CONFLICT"));
        mvc.perform(patch("/api/v1/admin/zones/layout").header("Authorization", ADMIN)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"New\",\"reason\":\"改名\"}"))
                .andExpect(status().isOk());
        assertEquals(2, version());
        assertEquals(null, jdbc.queryForObject("SELECT layout_image FROM zone WHERE id = 'layout'", byte[].class));
    }

    @Test
    void invalidSnapshotsNeverPartiallyRenameInsertOrReplaceImage() throws Exception {
        String[] invalid = {
            "[{\"id\":\"st_8101\",\"label\":\"Renamed\"}]",
            "[{\"id\":\"st_8101\",\"label\":\"a\"},{\"id\":\"st_8102\",\"label\":\"A\"}]",
            SEATS.replace("st_8102", "st_9999"),
            SEATS.replace("st_8102", "st_8101"),
            SEATS.replace("\"A-01\"", "\"A-01\",\"x\":1.01,\"y\":0.5"),
            SEATS.replace("\"A-01\"", "\"A-01\",\"x\":0.2"),
            SEATS.replace("A-01", "x".repeat(33))
        };
        for (String seats : invalid) {
            save(body(0, seats), encodedImage("png"), UUID.randomUUID().toString())
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
            assertEquals(0, version());
            assertEquals("A-01", jdbc.queryForObject("SELECT label FROM seat WHERE id = 8101", String.class));
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM audit", Integer.class));
        }
        save(body(0, SEATS).replace("维护布局", " "), null, UUID.randomUUID().toString())
                .andExpect(status().isBadRequest());
        save("{broken", null, UUID.randomUUID().toString()).andExpect(status().isBadRequest());
        save(body(0, SEATS.replace("\"A-01\"", "\"A-01\",\"x\":0.5,\"y\":0.5")), null,
                UUID.randomUUID().toString()).andExpect(status().isBadRequest());
    }

    @Test
    void corruptUnsupportedOversizeAndPixelBombImagesAreRejectedBeforeWrites() throws Exception {
        byte[] pixelBomb = encodedImage("png");
        ByteBuffer.wrap(pixelBomb).putInt(16, 6000).putInt(20, 4000);
        CRC32 crc = new CRC32();
        crc.update(pixelBomb, 12, 17);
        ByteBuffer.wrap(pixelBomb).putInt(29, (int) crc.getValue());
        byte[] png = encodedImage("png");
        byte[] jpeg = encodedImage("jpeg");
        byte[] badCrc = png.clone();
        badCrc[badCrc.length - 1] ^= 1;
        for (byte[] bytes : new byte[][] {
            new byte[0], "not an image".getBytes(), encodedImage("gif"),
            new byte[10 * 1024 * 1024 + 1], pixelBomb, badCrc,
                java.util.Arrays.copyOf(png, 45), java.util.Arrays.copyOf(png, png.length - 12),
                java.util.Arrays.copyOf(jpeg, jpeg.length - 2)
        }) {
            save(body(0, SEATS), bytes, UUID.randomUUID().toString())
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
            assertEquals(0, version());
        }
    }

    @Test
    void webpIsDecodedByInstalledImageIoProvider() throws Exception {
        byte[] webp = Base64.getDecoder().decode("UklGRiIAAABXRUJQVlA4IBYAAAAwAQCdASoBAAEADsD+JaQAA3AAAAAA");
        save(body(0, SEATS), webp, UUID.randomUUID().toString()).andExpect(status().isOk())
                .andExpect(jsonPath("$.image.media_type").value("image/webp"))
                .andExpect(jsonPath("$.image.width").value(1));
    }

    @Test
    void auditFailureRollsBackImageSeatVersionAndIdempotencyTogether() throws Exception {
        jdbc.execute("ALTER TABLE audit ADD CONSTRAINT reject_layout CHECK (action <> 'SAVE_SEAT_LAYOUT')");
        try {
            save(body(0, SEATS.replace("A-01", "Renamed")), encodedImage("png"), UUID.randomUUID().toString())
                    .andExpect(status().isInternalServerError());
        } finally {
            jdbc.execute("ALTER TABLE audit DROP CONSTRAINT reject_layout");
        }
        assertEquals(0, version());
        assertEquals("A-01", jdbc.queryForObject("SELECT label FROM seat WHERE id = 8101", String.class));
        assertEquals(null, jdbc.queryForObject("SELECT layout_image FROM zone WHERE id = 'layout'", byte[].class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM idempotency", Integer.class));
    }

    private ResultActions save(String json, byte[] image, String key) throws Exception {
        var builder = multipart("/api/v1/admin/zones/layout/layout").param("layout", json)
                .header("Authorization", ADMIN).header("Idempotency-Key", key);
        if (image != null) {
            builder.file(new MockMultipartFile("image", "floorplan.png", "image/png", image));
        }
        return mvc.perform(builder);
    }

    private long version() {
        return jdbc.queryForObject("SELECT layout_version FROM zone WHERE id = 'layout'", Long.class);
    }

    private static String body(long version, String seats) {
        return "{\"version\":" + version + ",\"reason\":\"维护布局\",\"seats\":" + seats + "}";
    }

    static byte[] encodedImage(String format) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(40, 20, BufferedImage.TYPE_INT_RGB), format, output);
        return output.toByteArray();
    }
}
