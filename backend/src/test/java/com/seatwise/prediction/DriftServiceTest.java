package com.seatwise.prediction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.ObjectMapper;

class DriftServiceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 10);
    private static final String MODEL = "d1-test";

    @TempDir
    Path calendarDir;

    private String url;
    private JdbcTemplate jdbc;
    private DriftService service;

    @BeforeEach
    void setUp() throws IOException {
        url = "jdbc:h2:mem:drift-" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000";
        jdbc = new JdbcTemplate(new DriverManagerDataSource(url, "sa", "sa"));
        createSchema();
        insertModel("ACTIVE", "{\"g2\":\"PASS\",\"g3\":\"PASS\"}");
        writeCalendar(TODAY.minusDays(2), LocalDate.of(2027, 12, 31));
        service = newService();
    }

    @Test
    void rollingMaeTriggersAfterFiveConsecutiveDaysAboveThreshold() {
        jdbc.update("INSERT INTO zone_capacity (zone_id, active_seat_count) VALUES (?, ?)",
                "A", 10);
        for (int daysAgo = 5; daysAgo >= 1; daysAgo--) {
            LocalDate day = TODAY.minusDays(daysAgo);
            insertPrediction(day, 0.2, 0.95);
            insertActivity(day, "A", 5, 0, 0);
        }

        Map<String, Object> report = service.report(TODAY);
        Map<String, Object> rolling = first(report, "rolling_mae");

        assertEquals("TRIGGERED", rolling.get("status"));
        assertEquals(0.3, number(rolling.get("mae")), 1e-6);
        assertEquals(5, rolling.get("days_observed"));
        assertEquals(5, rolling.get("consecutive_exceeded_days"));
        assertEquals(true, rolling.get("proxy_metric"));
        assertTrue(triggers(report).contains(DriftService.TRIGGER_MAE));
        assertFalse(triggers(report).contains(DriftService.TRIGGER_SHARE));
        assertFalse(triggers(report).contains(DriftService.TRIGGER_PORT));
    }

    @Test
    void missingDayPreventsRollingMaeAlertEvenWhenFourDaysExceed() {
        jdbc.update("INSERT INTO zone_capacity (zone_id, active_seat_count) VALUES (?, ?)",
                "A", 10);
        for (int daysAgo = 4; daysAgo >= 1; daysAgo--) {
            LocalDate day = TODAY.minusDays(daysAgo);
            insertPrediction(day, 0.2, 0.95);
            insertActivity(day, "A", 5, 0, 0);
        }

        Map<String, Object> report = service.report(TODAY);
        Map<String, Object> rolling = first(report, "rolling_mae");

        assertEquals("INSUFFICIENT_DATA", rolling.get("status"));
        assertEquals("INCOMPLETE_DAILY_OBSERVATIONS", rolling.get("reason"));
        assertEquals(4, rolling.get("days_observed"));
        assertEquals(4, rolling.get("consecutive_exceeded_days"));
        assertNull(rolling.get("mae"));
        assertFalse(triggers(report).contains(DriftService.TRIGGER_MAE));
    }

    @Test
    void shareShiftComparesSevenDayZoneSharesWithPreviousWeek() {
        for (int index = 0; index < 5; index++) {
            LocalDate baseline = TODAY.minusDays(14).plusDays(index);
            LocalDate recent = TODAY.minusDays(7).plusDays(index);
            insertActivity(baseline, "A", 8, 0, 0);
            insertActivity(baseline, "B", 2, 0, 0);
            insertActivity(recent, "A", 2, 0, 0);
            insertActivity(recent, "B", 8, 0, 0);
        }

        Map<String, Object> report = service.report(TODAY);
        Map<String, Object> share = first(report, "share_shift");

        assertEquals("TRIGGERED", share.get("status"));
        assertEquals("zone", share.get("group_type"));
        assertEquals(true, share.get("proxy_metric"));
        assertEquals(60.0, number(share.get("max_shift_pp")), 1e-6);
        List<?> items = (List<?>) share.get("items");
        assertEquals(2, items.size());
        Map<?, ?> first = (Map<?, ?>) items.getFirst();
        assertEquals("A", first.get("zone_id"));
        assertEquals(0.2, number(first.get("recent_share")), 1e-6);
        assertEquals(0.8, number(first.get("baseline_share")), 1e-6);
        assertEquals(60.0, number(first.get("shift_pp")), 1e-6);
        assertEquals(true, first.get("exceeded"));
        assertTrue(triggers(report).contains(DriftService.TRIGGER_SHARE));
    }

    @Test
    void portHealthUsesCalendarValidityInsteadOfManifestAge() throws IOException {
        writeCalendar(TODAY.minusDays(30), TODAY.plusDays(20));
        service = newService();

        Map<String, Object> valid = first(service.report(TODAY), "port_health");

        assertEquals("OK", valid.get("status"));
        assertEquals(true, valid.get("available"));
        assertEquals(false, valid.get("exceeded"));
        assertEquals(0L, number(valid.get("expired_days")));
        assertNull(valid.get("reason"));
        assertFalse(triggers(service.report(TODAY)).contains(DriftService.TRIGGER_PORT));
    }

    @Test
    void portHealthTriggersAtSevenDaysPastCalendarExpiry() throws IOException {
        writeCalendar(TODAY.minusDays(30), TODAY.minusDays(6));
        service = newService();

        Map<String, Object> expired = first(service.report(TODAY), "port_health");

        assertEquals("UNAVAILABLE", expired.get("status"));
        assertEquals(false, expired.get("available"));
        assertEquals(false, expired.get("exceeded"));
        assertEquals(6L, number(expired.get("expired_days")));
        assertEquals("CALENDAR_EXPIRED", expired.get("reason"));
        assertFalse(triggers(service.report(TODAY)).contains(DriftService.TRIGGER_PORT));

        writeCalendar(TODAY.minusDays(30), TODAY.minusDays(7));
        service = newService();
        Map<String, Object> report = service.report(TODAY);
        Map<String, Object> port = first(report, "port_health");

        assertEquals("TRIGGERED", port.get("status"));
        assertEquals(false, port.get("available"));
        assertEquals(true, port.get("exceeded"));
        assertEquals(7L, number(port.get("expired_days")));
        assertEquals("CALENDAR_EXPIRED", port.get("reason"));
        assertTrue(triggers(report).contains(DriftService.TRIGGER_PORT));
    }

    @Test
    void allThreeDriftTriggersCanBeDemonstratedTogether() throws IOException {
        jdbc.update("INSERT INTO zone_capacity (zone_id, active_seat_count) VALUES (?, ?)",
                "A", 10);
        for (int index = 0; index < 5; index++) {
            LocalDate baseline = TODAY.minusDays(14).plusDays(index);
            insertActivity(baseline, "A", 2, 0, 0);
            insertActivity(baseline, "B", 8, 0, 0);
        }
        for (int daysAgo = 5; daysAgo >= 1; daysAgo--) {
            LocalDate day = TODAY.minusDays(daysAgo);
            insertPrediction(day, 0.2, 0.95);
            insertActivity(day, "A", 5, 0, 0);
        }
        writeCalendar(TODAY.minusDays(30), TODAY.minusDays(7));
        service = newService();

        Map<String, Object> report = service.report(TODAY);

        assertEquals(List.of(DriftService.TRIGGER_MAE, DriftService.TRIGGER_SHARE,
                DriftService.TRIGGER_PORT), triggers(report));
    }

    @Test
    void activeModelThatFailsPublishGateIsReportedUnavailable() {
        jdbc.update("UPDATE model_version SET gates = ? WHERE model_version = ?",
                "{\"g2\":\"FAIL\",\"g3\":\"PASS\"}", MODEL);

        Map<String, Object> report = service.report(TODAY);
        Map<String, Object> rolling = first(report, "rolling_mae");

        assertEquals("MODEL_UNAVAILABLE", rolling.get("status"));
        assertEquals("ACTIVE_MODEL_NOT_PUBLISHABLE", rolling.get("reason"));
        assertFalse(triggers(report).contains(DriftService.TRIGGER_MAE));
    }

    private DriftService newService() {
        PredictionProperties properties = new PredictionProperties();
        properties.setCalendarDir(calendarDir.toString());
        properties.setReadonlyUrl(url);
        properties.setReadonlyUsername("sa");
        properties.setReadonlyPassword("sa");
        ObjectMapper mapper = new ObjectMapper();
        PredictionCalendar calendar = new PredictionCalendar(properties, mapper);
        return new DriftService(calendar, new ModelRepository(jdbc),
                new ModelGatePolicy(mapper), properties);
    }

    private void writeCalendar(LocalDate asOf, LocalDate validUntil) throws IOException {
        Files.writeString(calendarDir.resolve("kth_term_calendar.json"), """
                {"ranges":[{"start":"2026-01-01","end":"2027-12-31","phase":"in_term"}]}
                """);
        Files.writeString(calendarDir.resolve("manifest.json"), """
                {"as_of":"%s","valid_until":"%s","missing":[]}
                """.formatted(asOf, validUntil));
    }

    private void insertModel(String status, String gates) {
        jdbc.update("""
                INSERT INTO model_version
                    (model_version, family, status, trained_from, trained_to,
                     metrics, gates, artifact_file)
                VALUES (?, 'OCCUPANCY', ?, ?, ?, ?, ?, ?)
                """, MODEL, status, LocalDate.of(2024, 1, 1), LocalDate.of(2025, 1, 1),
                "{\"assumption_only\":false}", gates, "d1.onnx");
    }

    private void insertPrediction(LocalDate day, double p50, double coverage) {
        LocalDateTime slot = day.atTime(9, 0);
        jdbc.update("""
                INSERT INTO occupancy_prediction
                    (zone_id, slot_start, duration_minutes, model_version, feature_as_of,
                     band, probability, p50, p90, coverage, proxy_metric)
                VALUES ('A', ?, 30, ?, ?, 'MEDIUM', ?, ?, ?, ?, TRUE)
                """, Timestamp.valueOf(slot), MODEL, Timestamp.valueOf(slot.minusHours(1)),
                p50, p50, p50 + 0.1, coverage);
    }

    private void insertActivity(LocalDate day, String zone, int bookings, int cancelled,
            int noShow) {
        jdbc.update("""
                INSERT INTO booking_activity
                    (zone_id, slot_start, booking_count, cancelled_count, no_show_count)
                VALUES (?, ?, ?, ?, ?)
                """, zone, Timestamp.valueOf(day.atTime(9, 0)), bookings, cancelled, noShow);
    }

    private void createSchema() {
        jdbc.execute("""
                CREATE TABLE model_version (
                    model_version VARCHAR(32) PRIMARY KEY,
                    family VARCHAR(16) NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    trained_from DATE NOT NULL,
                    trained_to DATE NOT NULL,
                    metrics CLOB NOT NULL,
                    gates CLOB NOT NULL,
                    artifact_file VARCHAR(128) NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE occupancy_prediction (
                    zone_id VARCHAR(32) NOT NULL,
                    slot_start TIMESTAMP NOT NULL,
                    duration_minutes SMALLINT NOT NULL,
                    model_version VARCHAR(32) NOT NULL,
                    feature_as_of TIMESTAMP NOT NULL,
                    band VARCHAR(16) NOT NULL,
                    probability DOUBLE,
                    p50 DOUBLE,
                    p90 DOUBLE,
                    coverage DOUBLE NOT NULL,
                    proxy_metric BOOLEAN NOT NULL DEFAULT TRUE
                )
                """);
        jdbc.execute("""
                CREATE TABLE zone_capacity (
                    zone_id VARCHAR(32) PRIMARY KEY,
                    active_seat_count INT NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE VIEW v_prediction_zone_capacity AS
                SELECT zone_id, active_seat_count FROM zone_capacity
                """);
        jdbc.execute("""
                CREATE TABLE booking_activity (
                    zone_id VARCHAR(32) NOT NULL,
                    slot_start TIMESTAMP NOT NULL,
                    booking_count INT NOT NULL,
                    cancelled_count INT NOT NULL,
                    no_show_count INT NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE VIEW v_prediction_booking_activity AS
                SELECT zone_id, slot_start, booking_count, cancelled_count, no_show_count
                FROM booking_activity
                """);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> first(Map<String, Object> report, String key) {
        return ((List<Map<String, Object>>) report.get(key)).getFirst();
    }

    @SuppressWarnings("unchecked")
    private static List<String> triggers(Map<String, Object> report) {
        return (List<String>) report.get("triggered");
    }

    private static double number(Object value) {
        return ((Number) value).doubleValue();
    }
}
