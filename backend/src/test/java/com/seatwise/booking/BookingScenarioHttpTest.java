package com.seatwise.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.seatwise.auth.PasswordHasher;
import com.seatwise.common.PublicIds;
import com.seatwise.ops.FeatureFlagService;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:booking-scenario;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "seatwise.prediction.enabled=true"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(CheckInHttpTest.ClockConfig.class)
class BookingScenarioHttpTest {

    private static final String USER = "scenario-reader";
    private static final String DEVICE_SECRET = "scenario-device-secret";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private Clock clock;

    @Autowired
    private BookingEngineService bookings;

    @Autowired
    private FeatureFlagService flags;

    private long seatId;

    @BeforeEach
    void setUp() {
        for (String table : new String[]{"booking_rate_limit_bucket", "idempotency_lock", "idempotency",
                "booking_event", "credit_ledger", "waiting_list_entry", "booking", "device_session",
                "device", "audit", "seat", "zone", "occupancy_prediction"}) {
            jdbc.update("DELETE FROM " + table);
        }
        jdbc.update("INSERT INTO zone (id, name, open_from, open_to) VALUES ('east', 'East', '08:00', '22:00')");
        jdbc.update("INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-01', 'ACTIVE')");
        seatId = jdbc.queryForObject("SELECT id FROM seat WHERE label = 'E-01'", Long.class);
        jdbc.update("""
                INSERT INTO device (id, device_code, zone_id, secret_hash, enabled)
                VALUES ('scenario-device', 'scenario-terminal', 'east', ?, 1)
                """, PasswordHasher.hash(DEVICE_SECRET));
        jdbc.update("UPDATE model_version SET status = 'ROLLED_BACK' WHERE family = 'FIND_SEAT'");
        jdbc.update("UPDATE model_version SET status = 'ACTIVE' WHERE model_version = 'd2-2026w51'");
        flags.update(Map.of("prediction", true, "llm", false), "Reset isolated scenario", "scenario-runner", null);
        setNow("2026-06-01T02:50:00Z");
    }

    @ParameterizedTest(name = "booking lifecycle with {0}")
    @ValueSource(strings = {"PREDICTION_DISABLED", "MODEL_UNAVAILABLE", "NOT_READY"})
    void predictionFailureDoesNotBlockQrCheckInWalkingAwayReturnOrRelease(String reason) throws Exception {
        if (reason.equals("PREDICTION_DISABLED")) {
            flags.update(Map.of("prediction", false), "Scenario: prediction disabled", "scenario-runner", null);
        } else if (reason.equals("MODEL_UNAVAILABLE")) {
            jdbc.update("UPDATE model_version SET status = 'ROLLED_BACK' WHERE family = 'FIND_SEAT'");
        }
        mockMvc.perform(get("/api/v1/zones/east/find-seat-probability")
                        .header("Authorization", "Bearer STUDENT:" + USER)
                        .param("slot_start", "2026-06-01T03:00:00Z")
                        .param("duration_minutes", "120"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.probability").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.insufficient_reason").value(reason));
        assertEquals(false, flags.snapshot().llm());

        MvcResult created = mockMvc.perform(write("/bookings", USER).content("""
                        {"seat_id":"%s","slot_start":"2026-06-01T03:00:00Z","duration_minutes":120}
                        """.formatted(PublicIds.seat(seatId))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.state").value("PENDING_CHECKIN"))
                .andExpect(jsonPath("$.check_in_deadline").value("2026-06-01T03:15Z"))
                .andReturn();
        String booking = JsonPath.read(created.getResponse().getContentAsString(), "$.id");
        long id = PublicIds.parseBooking(booking);
        String path = "/bookings/" + booking;

        setNow("2026-06-01T03:05:00Z");
        mockMvc.perform(write(path + "/check-in", USER).content("{\"qr_token\":\"" + issueQr() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("IN_USE"));

        // Walking is deliberately unobserved; passing the old check-in deadline must not revoke admission.
        setNow("2026-06-01T03:16:00Z");
        assertEquals(0, bookings.releaseExpiredBookings(200, clock.instant()));
        expectBooking(booking, "IN_USE", 0);

        setNow("2026-06-01T03:20:00Z");
        mockMvc.perform(write(path + "/away", USER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("AWAY"));
        setNow("2026-06-01T03:49:59Z");
        assertEquals(0, bookings.releaseExpiredBookings(200, clock.instant()));
        expectBooking(booking, "AWAY", 0);
        mockMvc.perform(write(path + "/return", USER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("IN_USE"));
        setNow("2026-06-01T03:50:00Z");
        assertEquals(0, bookings.releaseExpiredBookings(200, clock.instant()));
        expectBooking(booking, "IN_USE", 0);

        setNow("2026-06-01T04:00:00Z");
        for (int retry = 0; retry < 2; retry++) {
            mockMvc.perform(write(path + "/release", USER))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("FINISHED"));
        }
        expectBooking(booking, "FINISHED", 1);
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM booking_event WHERE booking_id = ? AND event = 'STATE_FINISHED'",
                Integer.class, id));
        assertEquals(1, jdbc.queryForObject(
                "SELECT SUM(delta) FROM credit_ledger WHERE booking_id = ?", Integer.class, Long.toString(id)));
        mockMvc.perform(write("/bookings", "next-reader").content("""
                        {"seat_id":"%s","slot_start":"2026-06-01T04:00:00Z","duration_minutes":30}
                        """.formatted(PublicIds.seat(seatId))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.state").value("PENDING_CHECKIN"));
    }

    @Test
    void sessionEndReleasesCheckedInBookingWithoutRewardOrPenalty() throws Exception {
        String booking = createBooking(USER, "2026-06-01T03:00:00Z", 30);
        setNow("2026-06-01T03:05:00Z");
        mockMvc.perform(write("/bookings/" + booking + "/check-in", USER)
                        .content("{\"qr_token\":\"" + issueQr() + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("IN_USE"));
        setNow("2026-06-01T03:29:59Z");
        assertEquals(0, bookings.releaseExpiredBookings(200, clock.instant()));
        expectBooking(booking, "IN_USE", 0);
        setNow("2026-06-01T03:30:00Z");
        assertEquals(1, bookings.releaseExpiredBookings(200, clock.instant()));
        assertEquals(0, bookings.releaseExpiredBookings(200, clock.instant()));
        expectBooking(booking, "FINISHED", 0);
        mockMvc.perform(get("/api/v1/bookings/" + booking).header("Authorization", "Bearer STUDENT:" + USER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.settle_reason").value("SESSION_END"));
    }

    @Test
    void futureSlotCancellationOffersAndConfirmationKeepsPendingCheckIn() throws Exception {
        // Offer creation/confirmation still use wall time; this case deliberately uses a real future slot.
        setNow(Instant.now().toString());
        String start = LocalDate.now(ZoneOffset.UTC).plusDays(1).atTime(3, 0)
                .atOffset(ZoneOffset.UTC).toString();
        String holder = createBooking(USER, start, 60);
        String first = joinWaitlist("first-reader", start);
        joinWaitlist("second-reader", start);
        mockMvc.perform(write("/bookings/" + holder + "/cancel", USER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("CANCELLED"));
        mockMvc.perform(get("/api/v1/waitlist").header("Authorization", "Bearer STUDENT:first-reader"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].status").value("OFFERED"))
                .andExpect(jsonPath("$.items[0].expires_at").isNotEmpty());
        String offeredBooking = null;
        for (int retry = 0; retry < 2; retry++) {
            MvcResult confirmed = mockMvc.perform(write("/waitlist/" + first + "/confirm", "first-reader"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.state").value("PENDING_CHECKIN")).andReturn();
            String id = JsonPath.read(confirmed.getResponse().getContentAsString(), "$.id");
            if (offeredBooking != null) {
                assertEquals(offeredBooking, id);
            }
            offeredBooking = id;
        }
        mockMvc.perform(get("/api/v1/waitlist").header("Authorization", "Bearer STUDENT:first-reader"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].status").value("CONFIRMED"));
        mockMvc.perform(get("/api/v1/waitlist").header("Authorization", "Bearer STUDENT:second-reader"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].status").value("WAITING"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM booking WHERE user_id = 'first-reader'",
                Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM credit_ledger", Integer.class));
    }

    private String createBooking(String user, String start, int minutes) throws Exception {
        MvcResult result = mockMvc.perform(write("/bookings", user).content("""
                        {"seat_id":"%s","slot_start":"%s","duration_minutes":%d}
                        """.formatted(PublicIds.seat(seatId), start, minutes)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.state").value("PENDING_CHECKIN")).andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.id");
    }

    private String joinWaitlist(String user, String start) throws Exception {
        MvcResult result = mockMvc.perform(write("/waitlist", user).content("""
                        {"zone_id":"east","slot_start":"%s","duration_minutes":60}
                        """.formatted(start)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("WAITING")).andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.id");
    }

    private String issueQr() throws Exception {
        MvcResult login = mockMvc.perform(post("/api/v1/device/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"device_code":"scenario-terminal","secret":"%s"}
                                """.formatted(DEVICE_SECRET)))
                .andExpect(status().isOk()).andReturn();
        String token = JsonPath.read(login.getResponse().getContentAsString(), "$.device_token");
        MvcResult qr = mockMvc.perform(post("/api/v1/device/qr-token").header("X-Device-Token", token))
                .andExpect(status().isOk()).andReturn();
        return JsonPath.read(qr.getResponse().getContentAsString(), "$.qr_token");
    }

    private MockHttpServletRequestBuilder write(String path, String user) {
        return post("/api/v1" + path)
                .header("Authorization", "Bearer STUDENT:" + user)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON);
    }

    private void expectBooking(String booking, String state, int entries) throws Exception {
        mockMvc.perform(get("/api/v1/bookings/" + booking)
                        .header("Authorization", "Bearer STUDENT:" + USER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value(state))
                .andExpect(jsonPath("$.credit_entries.length()").value(entries));
    }

    private void setNow(String instant) {
        ((CheckInHttpTest.MutableClock) clock).setInstant(Instant.parse(instant));
    }
}
