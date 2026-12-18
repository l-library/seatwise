package com.seatwise.prediction;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
        "seatwise.prediction.enabled=true",
        "spring.datasource.url=jdbc:h2:mem:prediction-query;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class PredictionQueryHttpTest {

    private static final String TOKEN = "Bearer STUDENT:prediction-user";
    private static final String D1 = "d1-2026w51";
    private static final String D2 = "d2-2026w51";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    private LocalDateTime start;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM occupancy_prediction");
        jdbc.update("UPDATE model_version SET status = 'ROLLED_BACK' WHERE model_version = ?",
                D2 + "-persistence");
        jdbc.update("UPDATE model_version SET status = 'ACTIVE' WHERE model_version = ?", D2);
        jdbc.update("DELETE FROM zone");
        jdbc.update("INSERT INTO zone (id, name, open_from, open_to) VALUES (?, ?, ?, ?)",
                "zn_east", "东区", java.sql.Time.valueOf("08:00:00"), java.sql.Time.valueOf("22:00:00"));
        jdbc.update("INSERT INTO zone (id, name, open_from, open_to) VALUES (?, ?, ?, ?)",
                "zn_north", "北区", java.sql.Time.valueOf("09:00:00"), java.sql.Time.valueOf("20:00:00"));
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC).withSecond(0).withNano(0);
        start = now.plusMinutes(60).withMinute((now.getMinute() / 30) * 30).withSecond(0).withNano(0);
    }

    @Test
    void findSeatReturnsAllSixFieldsAndContext() throws Exception {
        insert("zn_east", start, D2, "HIGH", 0.80, 0.95, now());

        mockMvc.perform(get("/api/v1/zones/zn_east/find-seat-probability")
                        .header("Authorization", TOKEN)
                        .param("slot_start", local(start))
                        .param("duration_minutes", "30"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zone.id").value("zn_east"))
                .andExpect(jsonPath("$.zone.name").value("东区"))
                .andExpect(jsonPath("$.slot.start").value(local(start)))
                .andExpect(jsonPath("$.slot.end").value(local(start.plusMinutes(30))))
                .andExpect(jsonPath("$.feature_as_of").exists())
                .andExpect(jsonPath("$.model_version").value(D2))
                .andExpect(jsonPath("$.band").value("HIGH"))
                .andExpect(jsonPath("$.coverage").value(0.95))
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.probability").value(0.80))
                .andExpect(jsonPath("$.proxy_metric").value(true))
                .andExpect(jsonPath("$.context.data_sources").isArray())
                .andExpect(jsonPath("$.context.assumptions").isString())
                .andExpect(jsonPath("$.insufficient_reason").doesNotExist());
    }

    @Test
    void longerWindowUsesArrivalTimeProbability() throws Exception {
        insert("zn_east", start, D2, "HIGH", 0.80, 0.95, now());
        insert("zn_east", start.plusMinutes(30), D2, "MEDIUM", 0.60, 0.94, now());

        mockMvc.perform(get("/api/v1/zones/zn_east/find-seat-probability")
                        .header("Authorization", TOKEN)
                        .param("slot_start", local(start))
                        .param("duration_minutes", "60"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.probability").value(0.80))
                .andExpect(jsonPath("$.band").value("HIGH"))
                .andExpect(jsonPath("$.coverage").value(0.95));
    }

    @Test
    void twoHourWindowAlsoUsesArrivalTimeProbability() throws Exception {
        insert("zn_east", start, D2, "HIGH", 0.80, 0.95, now());
        insert("zn_east", start.plusMinutes(30), D2, "MEDIUM", 0.70, 0.95, now());
        insert("zn_east", start.plusMinutes(60), D2, "MEDIUM", 0.60, 0.95, now());
        insert("zn_east", start.plusMinutes(90), D2, "LOW", 0.50, 0.95, now());

        mockMvc.perform(get("/api/v1/zones/zn_east/find-seat-probability")
                        .header("Authorization", TOKEN)
                        .param("slot_start", local(start))
                        .param("duration_minutes", "120"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.probability").value(0.80))
                .andExpect(jsonPath("$.band").value("HIGH"));
    }

    @Test
    void coverageBelowGateHidesProbability() throws Exception {
        insert("zn_east", start, D2, "MEDIUM", 0.65, 0.89, now());

        mockMvc.perform(get("/api/v1/zones/zn_east/find-seat-probability")
                        .header("Authorization", TOKEN)
                        .param("slot_start", local(start))
                        .param("duration_minutes", "30"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.probability").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.band").value("MEDIUM"))
                .andExpect(jsonPath("$.coverage").value(0.89))
                .andExpect(jsonPath("$.insufficient_reason").value("COVERAGE_INSUFFICIENT"));
    }

    @Test
    void staleRowsAreNotReady() throws Exception {
        insert("zn_east", start, D2, "MEDIUM", 0.70, 0.96, now().minusHours(3));

        mockMvc.perform(get("/api/v1/zones/zn_east/find-seat-probability")
                        .header("Authorization", TOKEN)
                        .param("slot_start", local(start))
                        .param("duration_minutes", "30"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.insufficient_reason").value("NOT_READY"));
    }

    @Test
    void alternativesUseConfiguredWalkingAndRealCandidatePrediction() throws Exception {
        insert("zn_east", start, D2, "MEDIUM", 0.70, 0.96, now());
        insert("zn_north", start, D2, "HIGH", 0.85, 0.96, now());

        mockMvc.perform(get("/api/v1/zones/zn_east/alternatives")
                        .header("Authorization", TOKEN)
                        .param("slot_start", local(start))
                        .param("duration_minutes", "30")
                        .param("limit", "3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].zone.id").value("zn_north"))
                .andExpect(jsonPath("$.items[0].walking_minutes").value(7))
                .andExpect(jsonPath("$.items[0].reason").value("预计找座机会85%，当前区域70%"))
                .andExpect(jsonPath("$.items[0].probability").value(0.85));
    }

    @Test
    void timelineReadsD1OccupancyRows() throws Exception {
        insertD1("zn_east", start, D1, "MEDIUM", 0.55, 0.75, 0.96, now());
        insertD1("zn_east", start.plusMinutes(30), D1, "HIGH", 0.70, 0.90, 0.96, now());

        mockMvc.perform(get("/api/v1/zones/zn_east/occupancy-timeline")
                        .header("Authorization", TOKEN)
                        .param("from", local(start))
                        .param("to", local(start.plusMinutes(60))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.model_version").value(D1))
                .andExpect(jsonPath("$.series.length()").value(2))
                .andExpect(jsonPath("$.series[0].band").value("MEDIUM"))
                .andExpect(jsonPath("$.series[0].p50").value(0.55))
                .andExpect(jsonPath("$.series[0].p90").value(0.75))
                .andExpect(jsonPath("$.series[0].probability").value(
                        org.hamcrest.Matchers.nullValue()));
    }

    @Test
    void staleTimelinePointIsNotReturned() throws Exception {
        insertD1("zn_east", start, D1, "MEDIUM", 0.55, 0.75, 0.96, now());
        insertD1("zn_east", start.plusMinutes(30), D1, "HIGH", 0.70, 0.90, 0.96,
                now().minusDays(10));

        mockMvc.perform(get("/api/v1/zones/zn_east/occupancy-timeline")
                        .header("Authorization", TOKEN)
                        .param("from", local(start))
                        .param("to", local(start.plusMinutes(60))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.insufficient_reason").value("NOT_READY"))
                .andExpect(jsonPath("$.series.length()").value(0));
    }

    @Test
    void failedGateActiveD2DoesNotReturnProbability() throws Exception {
        jdbc.update("UPDATE model_version SET status = 'ROLLED_BACK' WHERE model_version = ?", D2);
        jdbc.update("UPDATE model_version SET status = 'ACTIVE' WHERE model_version = ?",
                D2 + "-persistence");

        mockMvc.perform(get("/api/v1/zones/zn_east/find-seat-probability")
                        .header("Authorization", TOKEN)
                        .param("slot_start", local(start))
                        .param("duration_minutes", "30"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.probability").value(
                        org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.insufficient_reason").value("MODEL_UNAVAILABLE"));
    }

    private void insertD1(String zone, LocalDateTime slot, String model, String band,
            Double p50, Double p90, Double coverage, LocalDateTime featureAsOf) {
        jdbc.update("""
                INSERT INTO occupancy_prediction
                    (zone_id, slot_start, duration_minutes, model_version, feature_as_of,
                     band, probability, p50, p90, coverage, proxy_metric)
                VALUES (?, ?, 30, ?, ?, ?, NULL, ?, ?, ?, TRUE)
                """, zone, Timestamp.valueOf(slot), model, Timestamp.valueOf(featureAsOf),
                band, p50, p90, coverage);
    }

    private void insert(String zone, LocalDateTime slot, String model, String band,
            Double probability, Double coverage, LocalDateTime featureAsOf) {
        jdbc.update("""
                INSERT INTO occupancy_prediction
                    (zone_id, slot_start, duration_minutes, model_version, feature_as_of,
                     band, probability, coverage, proxy_metric)
                VALUES (?, ?, 30, ?, ?, ?, ?, ?, TRUE)
                """, zone, Timestamp.valueOf(slot), model, Timestamp.valueOf(featureAsOf),
                band, probability, coverage);
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC).withSecond(0).withNano(0);
    }

    private static String local(LocalDateTime utc) {
        return utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(SHANGHAI)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }
}
