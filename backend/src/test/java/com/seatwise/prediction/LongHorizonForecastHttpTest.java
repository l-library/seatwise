package com.seatwise.prediction;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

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
    private static final List<Double> DEMAND = List.of(
            2145.0, 2245.0, 5003.0, 4985.0, 4683.0, 3235.0, 3049.0, 2131.0,
            2044.0, 3395.0, 3622.0, 4346.0, 4208.0, 3942.0, 3231.0, 2479.0,
            3751.0, 3001.0, 3984.0, 3827.0, 3618.0, 2706.0, 2054.0, 3166.0,
            2754.0, 1480.0, 1554.0, 1219.0);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM daily_demand_history");
        jdbc.update("DELETE FROM simulation_history_log");
        jdbc.update("DELETE FROM zone WHERE id = ?", ZONE);
        jdbc.update("""
                INSERT INTO zone
                    (id, name, open_from, open_to, capacity, status)
                VALUES (?, ?, TIME '08:00:00', TIME '22:00:00', 55, 'ACTIVE')
                """, ZONE, ZONE);
        for (int index = 0; index < DEMAND.size(); index++) {
            LocalDate day = ANCHOR.minusDays(DEMAND.size() - 1L - index);
            jdbc.update("""
                    INSERT INTO daily_demand_history (demand_date, demand, source)
                    VALUES (?, ?, 'HKUST_DEMAND_REMAPPED')
                    """, Date.valueOf(day), DEMAND.get(index));
        }
        for (int day = 0; day < 28; day++) {
            LocalDate date = ANCHOR.minusDays(27L - day);
            for (int hour = 0; hour < 24; hour++) {
                jdbc.update("""
                        INSERT INTO simulation_history_log
                            (slot_start, zone_id, capacity, occupied, sample_count, source)
                        VALUES (?, ?, 55, 27.5, 1, 'KTH_FAKE')
                        """, Timestamp.valueOf(LocalDateTime.of(date.getYear(), date.getMonth(),
                        date.getDayOfMonth(), hour, 0)), ZONE);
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
                .andExpect(jsonPath("$.demand_model_version").value("b3-7d-2026w51"))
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
        jdbc.update("DELETE FROM daily_demand_history");
        mockMvc.perform(get("/api/v1/zones/{zoneId}/long-horizon-forecast", ZONE)
                        .header("Authorization", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.insufficient_reason").value("NOT_READY"))
                .andExpect(jsonPath("$.demand_ratios.length()").value(0))
                .andExpect(jsonPath("$.series.length()").value(0));
    }

    @Test
    void lowKthCoverageHidesNumbers() throws Exception {
        for (int day = 0; day < 28; day++) {
            LocalDate date = ANCHOR.minusDays(27L - day);
            for (int hour = 0; hour < 5; hour++) {
                jdbc.update("""
                        DELETE FROM simulation_history_log
                        WHERE zone_id = ? AND slot_start = ?
                        """, ZONE, Timestamp.valueOf(date.atTime(hour, 0)));
            }
        }
        mockMvc.perform(get("/api/v1/zones/{zoneId}/long-horizon-forecast", ZONE)
                        .header("Authorization", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.insufficient_reason")
                        .value("COVERAGE_INSUFFICIENT"))
                .andExpect(jsonPath("$.series.length()").value(0));
    }
}
