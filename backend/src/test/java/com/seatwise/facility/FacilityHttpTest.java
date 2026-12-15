package com.seatwise.facility;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;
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

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:facility-http;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FacilityHttpTest {

    private static final String ADMIN = "Bearer ADMIN:admin-facility";
    private static final String STUDENT = "Bearer STUDENT:student-facility";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void resetDatabase() {
        jdbc.update("DELETE FROM audit");
        jdbc.update("DELETE FROM zone_closure");
        jdbc.update("DELETE FROM booking_event");
        jdbc.update("DELETE FROM idempotency_lock");
        jdbc.update("DELETE FROM idempotency");
        jdbc.update("DELETE FROM booking");
        jdbc.update("DELETE FROM seat");
        jdbc.update("DELETE FROM zone");
        jdbc.update("DELETE FROM booking_rate_limit_bucket");
    }

    @Test
    void nameOnlyUpdateWorksForLegacyZoneWithoutCapacity() throws Exception {
        jdbc.update("""
                INSERT INTO zone (id, name, open_from, open_to, capacity, status)
                VALUES ('legacy', 'Legacy', '08:00', '22:00', NULL, 'ACTIVE')
                """);

        mockMvc.perform(patch("/api/v1/admin/zones/legacy")
                        .header("Authorization", ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"Legacy A","reason":"统一命名"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Legacy A"));
    }

    @Test
    void adminCanMaintainZoneAndImportSeatsWithPerLineErrors() throws Exception {
        String createdBody = mockMvc.perform(post("/api/v1/admin/zones")
                        .header("Authorization", ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"东区","capacity":2,"open_from":"08:00","open_to":"22:00","reason":"新建东区"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andExpect(jsonPath("$.capacity").value(2))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.seat_total").value(0))
                .andReturn().getResponse().getContentAsString();
        String zoneId = com.jayway.jsonpath.JsonPath.read(createdBody, "$.id");

        mockMvc.perform(patch("/api/v1/admin/zones/" + zoneId)
                        .header("Authorization", ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"东区 A","capacity":3,"status":"CLOSED","reason":"调整容量"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("东区 A"))
                .andExpect(jsonPath("$.capacity").value(3))
                .andExpect(jsonPath("$.status").value("CLOSED"));

        MockMultipartFile csv = new MockMultipartFile(
                "file", "seats.csv", "text/csv",
                "label\nA-01\nA-01\n\n\"B-02\"\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        mockMvc.perform(multipart("/api/v1/admin/zones/" + zoneId + "/seats/import")
                        .file(csv)
                        .param("reason", "秋季新增座位")
                        .header("Authorization", ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.imported").value(2))
                .andExpect(jsonPath("$.skipped").value(2))
                .andExpect(jsonPath("$.errors[0].line").value(3))
                .andExpect(jsonPath("$.errors[1].line").value(4));

        mockMvc.perform(get("/api/v1/admin/zones/" + zoneId + "/seats")
                        .header("Authorization", ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].label").value("A-01"))
                .andExpect(jsonPath("$.items[0].status").value("ACTIVE"));
        String seatId = "st_" + jdbc.queryForObject(
                "SELECT id FROM seat WHERE label = 'A-01'", Long.class);
        mockMvc.perform(patch("/api/v1/admin/seats/" + seatId)
                        .header("Authorization", ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"DISABLED","reason":"椅背损坏"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(seatId))
                .andExpect(jsonPath("$.status").value("DISABLED"));
        assertEquals("DISABLED", jdbc.queryForObject(
                "SELECT status FROM seat WHERE label = 'A-01'", String.class));

        Integer audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit", Integer.class);
        assertEquals(4, audits);
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM audit WHERE action = 'IMPORT_SEATS'
                """, Integer.class));
    }

    @Test
    void configuredZoneCapacityStopsOverlappingBookingsBeforeAllSeatsAreUsed() throws Exception {
        jdbc.update("INSERT INTO zone (id, name, open_from, open_to, capacity, status) "
                + "VALUES ('east', 'East', '08:00', '22:00', 1, 'ACTIVE')");
        jdbc.update("INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-01', 'ACTIVE')");
        jdbc.update("INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-02', 'ACTIVE')");
        long firstSeat = jdbc.queryForObject(
                "SELECT id FROM seat WHERE label = 'E-01'", Long.class);
        long secondSeat = jdbc.queryForObject(
                "SELECT id FROM seat WHERE label = 'E-02'", Long.class);

        mockMvc.perform(post("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:student-capacity-a")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bookingBody(firstSeat)))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:student-capacity-b")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bookingBody(secondSeat)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.violations[0].code").value("QUOTA_FULL"));
    }

    private static String bookingBody(long seatId) {
        return """
                {"seat_id":"st_%d","slot_start":"2030-02-01T03:00:00Z","duration_minutes":30}
                """.formatted(seatId);
    }

    @Test
    void closureRejectsOverlappingBookingAndMarksSeatMapClosed() throws Exception {
        jdbc.update("INSERT INTO zone (id, name, open_from, open_to, capacity, status) "
                + "VALUES ('east', 'East', '08:00', '22:00', 10, 'ACTIVE')");
        jdbc.update("INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-01', 'ACTIVE')");
        long seatId = jdbc.queryForObject("SELECT id FROM seat WHERE label = 'E-01'", Long.class);
        jdbc.update("""
                INSERT INTO booking
                    (user_id, seat_id, slot_start, slot_end, state, policy_version,
                     grace_period_minutes, check_in_deadline)
                VALUES ('student-old', ?, '2030-01-01 03:00:00', '2030-01-01 04:00:00',
                        'PENDING_CHECKIN', 1, 15, '2030-01-01 03:15:00')
                """, seatId);

        mockMvc.perform(post("/api/v1/admin/zones/east/closures")
                        .header("Authorization", ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"from":"2030-01-01T03:00:00Z","to":"2030-01-01T05:00:00Z","reason":"设备检修"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.violations[0].code").value("CLOSURE_CONFLICT"));

        jdbc.update("DELETE FROM booking");
        mockMvc.perform(post("/api/v1/admin/zones/east/closures")
                        .header("Authorization", ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"from":"2030-01-01T03:00:00Z","to":"2030-01-01T05:00:00Z","reason":"设备检修"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("cl_1"))
                .andExpect(jsonPath("$.reason").value("设备检修"));

        mockMvc.perform(get("/api/v1/zones/east/seats")
                        .param("slot_start", "2030-01-01T03:30:00Z")
                        .param("duration_minutes", "30")
                        .header("Authorization", STUDENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.seats[0].status").value("CLOSED"));

        mockMvc.perform(post("/api/v1/bookings")
                        .header("Authorization", STUDENT)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"seat_id":"st_%d","slot_start":"2030-01-01T03:30:00Z","duration_minutes":30}
                                """.formatted(seatId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.violations[0].code").value("ZONE_CLOSED"));
    }
}
