package com.seatwise.prediction;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.seatwise.insight.ForecastHistoryService;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:long-horizon-http;MODE=MySQL;"
                + "DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "spring.datasource.password=sa",
        "seatwise.prediction.enabled=true",
        "seatwise.prediction.readonly-url=jdbc:h2:mem:long-horizon-http;MODE=MySQL;"
                + "DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "seatwise.prediction.readonly-username=sa",
        "seatwise.prediction.readonly-password=sa"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class LongHorizonForecastHttpTest {

    private static final String TOKEN = "Bearer STUDENT:u2023011";
    private static final String ZONE = "Ångdomen";
    private static final LocalDate ANCHOR = LocalDate.of(2025, 6, 2);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ForecastHistoryService history;

    @Autowired
    private ObjectMapper mapper;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM booking_event");
        jdbc.update("DELETE FROM booking");
        jdbc.update("DELETE FROM seat");
        jdbc.update("DELETE FROM daily_demand_history");
        jdbc.update("DELETE FROM simulation_history_log");
        jdbc.update("DELETE FROM zone WHERE id = ?", ZONE);
        jdbc.update("""
                INSERT INTO zone
                    (id, name, open_from, open_to, capacity, status)
                VALUES (?, ?, TIME '00:00:00', TIME '23:59:00', 55, 'ACTIVE')
                """, ZONE, ZONE);
        for (int user = 1; user <= 5; user++) {
            jdbc.update("INSERT INTO seat (id, zone_id, label) VALUES (?, ?, ?)", user, ZONE, "A-" + user);
        }
        seedHistory(ANCHOR, 5);
    }

    private void seedHistory(LocalDate anchor, int users) {
        for (int day = 0; day < 28; day++) {
            LocalDate date = anchor.minusDays(27L - day);
            var start = date.atStartOfDay().atOffset(ZoneOffset.ofHours(8))
                    .withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
            for (int user = 1; user <= users; user++) {
                long id = day * (long) users + user;
                jdbc.update("""
                        INSERT INTO booking (id, user_id, seat_id, slot_start, slot_end, state,
                            policy_version, grace_period_minutes, check_in_deadline, created_at)
                        VALUES (?, ?, ?, ?, ?, 'FINISHED', 1, 15, ?, ?)
                        """, id, "reader-" + user, (user - 1) % 5 + 1, Timestamp.valueOf(start),
                        Timestamp.valueOf(start.plusDays(1)), Timestamp.valueOf(start.plusMinutes(15)),
                        Timestamp.valueOf(start.minusHours(1)));
                jdbc.update("""
                        INSERT INTO booking_event (booking_id, event, actor, at)
                        VALUES (?, 'STATE_IN_USE', 'reader', ?), (?, 'STATE_FINISHED', 'reader', ?)
                        """, id, Timestamp.valueOf(start), id, Timestamp.valueOf(start.plusDays(1).minusMinutes(1)));
            }
        }
    }

    @Test
    void forecastsSevenDaysOfHourlyOccupancyAndFindSeatProbability() throws Exception {
        mockMvc.perform(get("/api/v1/zones/{zoneId}/long-horizon-forecast",
                        ZONE)
                        .header("Authorization", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.horizon_days").value(7))
                .andExpect(jsonPath("$.granularity").value("hour"))
                .andExpect(jsonPath("$.proxy_metric").value(true))
                .andExpect(jsonPath("$.anchor_date").value("2025-06-02"))
                .andExpect(jsonPath("$.demand_ratios.length()").value(7))
                .andExpect(jsonPath("$.series.length()").value(168))
                .andExpect(jsonPath("$.series[0].p50").isNumber())
                .andExpect(jsonPath("$.series[0].p90").isNumber())
                .andExpect(jsonPath("$.series[0].find_seat_probability").isNumber())
                .andExpect(jsonPath("$.series[0].band").isString())
                .andExpect(jsonPath("$.demand_model_version").value("b3-7d-presence-v1"))
                .andExpect(jsonPath("$.find_seat_model_version").value("d2-2026w51"));
    }

    @Test
    void unknownZoneIsNotFound() throws Exception {
        mockMvc.perform(get("/api/v1/zones/{zoneId}/long-horizon-forecast", "missing")
                        .header("Authorization", TOKEN))
                .andExpect(status().isNotFound());
    }

    @Test
    void explicitFromKeepsAnchorAndRequestedDays() throws Exception {
        mockMvc.perform(get("/api/v1/zones/{zoneId}/long-horizon-forecast", ZONE)
                        .param("from", "2025-06-03")
                        .param("days", "3")
                        .header("Authorization", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.anchor_date").value("2025-06-02"))
                .andExpect(jsonPath("$.target_start").value("2025-06-03"))
                .andExpect(jsonPath("$.horizon_days").value(3))
                .andExpect(jsonPath("$.demand_ratios.length()").value(3))
                .andExpect(jsonPath("$.series.length()").value(72));
    }

    @Test
    void oneDayUsesShanghaiCalendarDay() throws Exception {
        mockMvc.perform(get("/api/v1/zones/{zoneId}/long-horizon-forecast", ZONE)
                        .param("from", "2025-06-03")
                        .param("days", "1")
                        .header("Authorization", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.target_start").value("2025-06-03"))
                .andExpect(jsonPath("$.demand_ratios[0].target_date").value("2025-06-03"))
                .andExpect(jsonPath("$.series.length()").value(24))
                .andExpect(jsonPath("$.series[0].slot_start")
                        .value("2025-06-03T00:00:00+08:00"))
                .andExpect(jsonPath("$.series[0].hour").value(0))
                .andExpect(jsonPath("$.series[23].slot_start")
                        .value("2025-06-03T23:00:00+08:00"))
                .andExpect(jsonPath("$.series[23].hour").value(23));
    }

    @Test
    void d2FailureClearsPredictionFields() throws Exception {
        String original = jdbc.queryForObject(
                "SELECT artifact_file FROM model_version WHERE family = 'FIND_SEAT'"
                        + " AND status = 'ACTIVE'", String.class);
        try {
            jdbc.update("UPDATE model_version SET artifact_file = ?"
                            + " WHERE family = 'FIND_SEAT' AND status = 'ACTIVE'",
                    "b3-demand-7d-2026w51.onnx");
            mockMvc.perform(get("/api/v1/zones/{zoneId}/long-horizon-forecast", ZONE)
                            .header("Authorization", TOKEN))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.available").value(false))
                    .andExpect(jsonPath("$.insufficient_reason")
                            .value("MODEL_UNAVAILABLE"))
                    .andExpect(jsonPath("$.demand_ratios.length()").value(0))
                    .andExpect(jsonPath("$.series.length()").value(0))
                    .andExpect(jsonPath("$.anchor_date").doesNotExist())
                    .andExpect(jsonPath("$.data_notes").doesNotExist());
        } finally {
            jdbc.update("UPDATE model_version SET artifact_file = ?"
                            + " WHERE family = 'FIND_SEAT' AND status = 'ACTIVE'",
                    original);
        }
    }

    @Test
    void missingDemandHistoryHidesNumbers() throws Exception {
        jdbc.update("DELETE FROM booking_event");
        mockMvc.perform(get("/api/v1/zones/{zoneId}/long-horizon-forecast", ZONE)
                        .header("Authorization", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.insufficient_reason").value("NOT_READY"))
                .andExpect(jsonPath("$.demand_ratios.length()").value(0))
                .andExpect(jsonPath("$.series.length()").value(0));
    }

    @Test
    void sparsePresenceCoverageHidesNumbers() throws Exception {
        jdbc.update("UPDATE booking SET slot_start = DATEADD('HOUR', 5, slot_start)");
        mockMvc.perform(get("/api/v1/zones/{zoneId}/long-horizon-forecast", ZONE)
                        .header("Authorization", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.insufficient_reason").value("COVERAGE_INSUFFICIENT"))
                .andExpect(jsonPath("$.series.length()").value(0));
    }

    @Test
    void movingBookingHistoryMovesTheForecastWithoutTrainingSeeds() throws Exception {
        jdbc.update("DELETE FROM booking_event");
        jdbc.update("DELETE FROM booking");
        seedHistory(LocalDate.of(2026, 12, 19), 5);
        mockMvc.perform(get("/api/v1/zones/{zoneId}/long-horizon-forecast", ZONE)
                        .header("Authorization", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.anchor_date").value("2026-12-19"))
                .andExpect(jsonPath("$.target_start").value("2026-12-20"))
                .andExpect(jsonPath("$.feature_as_of").value("2026-12-19T23:59:59+08:00"))
                .andExpect(jsonPath("$.anchor_mean_demand").value(5.0))
                .andExpect(jsonPath("$.baseline_source").value("BOOKING_EVENTS"))
                .andExpect(jsonPath("$.series.length()").value(168));
    }

    @Test
    void changingAttendanceUnitsDoesNotChangeDemandRatios() throws Exception {
        String before = mockMvc.perform(get("/api/v1/zones/{zoneId}/long-horizon-forecast", ZONE)
                        .header("Authorization", TOKEN))
                .andExpect(jsonPath("$.available").value(true))
                .andReturn().getResponse().getContentAsString();
        jdbc.update("DELETE FROM booking_event");
        jdbc.update("DELETE FROM booking");
        seedHistory(ANCHOR, 50);
        String after = mockMvc.perform(get("/api/v1/zones/{zoneId}/long-horizon-forecast", ZONE)
                        .header("Authorization", TOKEN))
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.anchor_mean_demand").value(50.0))
                .andReturn().getResponse().getContentAsString();
        org.junit.jupiter.api.Assertions.assertEquals(
                mapper.readTree(before).path("demand_ratios"), mapper.readTree(after).path("demand_ratios"));
    }

    @Test
    void modelWithoutInputScaleContractHidesNumbers() throws Exception {
        String original = jdbc.queryForObject("SELECT metrics FROM model_version"
                + " WHERE family = 'DAILY_DEMAND_7D' AND status = 'ACTIVE'", String.class);
        try {
            jdbc.update("UPDATE model_version SET metrics = '{}'"
                    + " WHERE family = 'DAILY_DEMAND_7D' AND status = 'ACTIVE'");
            mockMvc.perform(get("/api/v1/zones/{zoneId}/long-horizon-forecast", ZONE)
                            .header("Authorization", TOKEN))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.available").value(false))
                    .andExpect(jsonPath("$.insufficient_reason").value("MODEL_UNAVAILABLE"))
                    .andExpect(jsonPath("$.series.length()").value(0));
        } finally {
            jdbc.update("UPDATE model_version SET metrics = ?"
                    + " WHERE family = 'DAILY_DEMAND_7D' AND status = 'ACTIVE'", original);
        }
    }

    @Test
    void historicalFromDoesNotUseLaterEventsOrCurrentState() throws Exception {
        var before = history.snapshot(ZONE, ANCHOR.plusDays(1)).orElseThrow();
        jdbc.update("UPDATE booking SET state = 'CANCELLED'");
        jdbc.update("""
                INSERT INTO booking_event (booking_id, event, actor, at)
                SELECT id, 'STATE_CANCELLED', 'reader', TIMESTAMP '2025-06-04 00:00:00' FROM booking
                """);
        org.junit.jupiter.api.Assertions.assertEquals(before,
                history.snapshot(ZONE, ANCHOR.plusDays(1)).orElseThrow());
        mockMvc.perform(get("/api/v1/zones/{zoneId}/long-horizon-forecast", ZONE)
                        .param("from", "2025-06-03").header("Authorization", TOKEN))
                .andExpect(jsonPath("$.available").value(true));
    }
}
