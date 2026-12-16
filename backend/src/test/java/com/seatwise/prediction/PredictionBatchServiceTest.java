package com.seatwise.prediction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.seatwise.ops.FeatureFlagService;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.ObjectMapper;

class PredictionBatchServiceTest {

    private static final String D1 = "d1-test";
    private static final String D2 = "d2-test";

    @Test
    void emptyHistoryDoesNotOverwriteExistingRows() {
        Fixture fixture = fixture(89.0);
        fixture.insertOldRow("KTH Library", fixture.firstSlot, D2, 0.9);
        assertEquals(0, fixture.service.runBatch());
        assertEquals(1, fixture.count("KTH Library", D2));
        assertEquals(0, fixture.count("KTH Library", D1));
    }

    @Test
    void d2FailurePreservesFailedZoneOldRowsAndPublishesOtherZones() {
        Fixture fixture = fixture(89.0);
        fixture.addZone("Newton", 94.0);
        fixture.insertHistory("KTH Library", 89.0);
        fixture.insertHistory("Newton", 94.0);
        fixture.insertOldRow("Newton", fixture.firstSlot, D2, 0.9);
        fixture.scorer.failD2AtCapacityAbove = 90.0;

        int written = fixture.service.runBatch();

        assertEquals(8, written);
        assertEquals(4, fixture.count("KTH Library", D1));
        assertEquals(4, fixture.count("KTH Library", D2));
        assertEquals(0, fixture.count("Newton", D1));
        assertEquals(1, fixture.count("Newton", D2));
        assertEquals(0.9, fixture.probability("Newton", D2));
    }

    @Test
    void incompleteHistoryDoesNotPublishEvenWithNewRowPresent() {
        Fixture fixture = fixture(89.0);
        fixture.insertOldRow("KTH Library", fixture.firstSlot, D2, 0.9);
        fixture.insertHistory("KTH Library", 89.0);
        fixture.jdbc.update("DELETE FROM demo_activity WHERE slot_start = ?",
                Timestamp.valueOf(fixture.firstSlot.minusMinutes(30)));

        assertEquals(0, fixture.service.runBatch());
        assertEquals(1, fixture.count("KTH Library", D2));
    }

    private static Fixture fixture(double capacity) {
        String url = "jdbc:h2:mem:batch-" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000";
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, "sa", "sa");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        createSchema(jdbc);
        jdbc.update("INSERT INTO model_version "
                + "(model_version, family, status, trained_from, trained_to, metrics, gates, "
                + "artifact_file) VALUES (?, ?, 'ACTIVE', ?, ?, ?, ?, ?)",
                D1, "OCCUPANCY", LocalDate.of(2024, 1, 1), LocalDate.of(2025, 1, 1),
                "{\"baseline\":false}", "{\"g2\":\"PASS\",\"g3\":\"PASS\"}", "d1.onnx");
        jdbc.update("INSERT INTO model_version "
                + "(model_version, family, status, trained_from, trained_to, metrics, gates, "
                + "artifact_file) VALUES (?, ?, 'ACTIVE', ?, ?, ?, ?, ?)",
                D2, "FIND_SEAT", LocalDate.of(2024, 1, 1), LocalDate.of(2025, 1, 1),
                "{\"baseline\":false}", "{\"g2\":\"PASS\",\"g3\":\"PASS\"}", "d2.onnx");
        jdbc.update("INSERT INTO demo_zone (zone_id, active_seat_count) VALUES (?, ?)",
                "KTH Library", capacity);
        PredictionProperties properties = new PredictionProperties();
        properties.setReadonlyUrl(url);
        properties.setReadonlyUsername("sa");
        properties.setReadonlyPassword("sa");
        properties.setModelDir("../ml/artifacts");
        properties.setCalendarDir("../ml/data/external");
        ObjectMapper mapper = new ObjectMapper();
        PredictionScorer scorer = new FakeScorer(properties, mapper);
        PredictionCalendar calendar = new PredictionCalendar(properties, mapper);
        ModelRepository repository = new ModelRepository(jdbc);
        FeatureFlagService featureFlags = mock(FeatureFlagService.class);
        when(featureFlags.enabled("prediction")).thenReturn(true);
        PredictionBatchService service = new PredictionBatchService(
                scorer, calendar, repository, new ModelGatePolicy(mapper), properties,
                featureFlags);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC)
                .withSecond(0).withNano(0);
        LocalDateTime firstSlot = now.withMinute((now.getMinute() / 30) * 30)
                .plusMinutes(30);
        return new Fixture(jdbc, service, firstSlot, (FakeScorer) scorer);
    }

    private static void createSchema(JdbcTemplate jdbc) {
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
                    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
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
                    proxy_metric BOOLEAN NOT NULL DEFAULT TRUE,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    CONSTRAINT uk_occupancy_prediction
                        UNIQUE (zone_id, slot_start, duration_minutes, model_version)
                )
                """);
        jdbc.execute("CREATE TABLE demo_zone (zone_id VARCHAR(32) NOT NULL, "
                + "active_seat_count INT NOT NULL)");
        jdbc.execute("""
                CREATE TABLE demo_activity (
                    zone_id VARCHAR(32) NOT NULL,
                    slot_start TIMESTAMP NOT NULL,
                    booking_count INT NOT NULL,
                    cancelled_count INT NOT NULL,
                    no_show_count INT NOT NULL
                )
                """);
        jdbc.execute("CREATE VIEW v_prediction_zone_capacity AS "
                + "SELECT zone_id, active_seat_count FROM demo_zone");
        jdbc.execute("""
                CREATE VIEW v_prediction_booking_activity AS
                SELECT zone_id, slot_start, booking_count, cancelled_count, no_show_count
                FROM demo_activity
                """);
    }

    private static final class FakeScorer extends PredictionScorer {
        private Double failD2AtCapacityAbove;

        private FakeScorer(PredictionProperties properties, ObjectMapper mapper) {
            super(properties, mapper);
        }

        @Override
        public boolean available(String artifactFile) {
            return true;
        }

        @Override
        public float[] quantiles(String artifactFile, Map<String, float[]> inputs) {
            return new float[]{0.6f, 0.7f, 0.6f, 0.7f, 0.6f, 0.7f, 0.6f, 0.7f};
        }

        @Override
        public float findSeatProbability(String artifactFile, Map<String, float[]> inputs) {
            float capacity = inputs.get("seat_context")[0];
            if (failD2AtCapacityAbove != null && capacity > failD2AtCapacityAbove) {
                throw new IllegalStateException("injected D2 failure");
            }
            return 0.8f;
        }
    }

    private static final class Fixture {
        private final JdbcTemplate jdbc;
        private final PredictionBatchService service;
        private final LocalDateTime firstSlot;
        private final FakeScorer scorer;

        private Fixture(JdbcTemplate jdbc, PredictionBatchService service,
                LocalDateTime firstSlot, FakeScorer scorer) {
            this.jdbc = jdbc;
            this.service = service;
            this.firstSlot = firstSlot;
            this.scorer = scorer;
        }

        private void addZone(String zoneId, double capacity) {
            jdbc.update("INSERT INTO demo_zone (zone_id, active_seat_count) VALUES (?, ?)",
                    zoneId, capacity);
        }

        private void insertHistory(String zoneId, double capacity) {
            for (int back = 24; back >= 1; back--) {
                jdbc.update("INSERT INTO demo_activity "
                        + "(zone_id, slot_start, booking_count, cancelled_count, no_show_count) "
                        + "VALUES (?, ?, ?, 0, 0)",
                        zoneId, Timestamp.valueOf(firstSlot.minusMinutes(30L * back)),
                        Math.max(5, (int) Math.round(capacity * 0.2)));
            }
        }

        private void insertOldRow(String zoneId, LocalDateTime slot, String model, double value) {
            jdbc.update("""
                    INSERT INTO occupancy_prediction
                        (zone_id, slot_start, duration_minutes, model_version, feature_as_of,
                         band, probability, p50, p90, coverage, proxy_metric)
                    VALUES (?, ?, 30, ?, ?, 'HIGH', ?, NULL, NULL, 1.0, TRUE)
                    """, zoneId, Timestamp.valueOf(slot), model, Timestamp.valueOf(slot), value);
        }

        private int count(String zoneId, String model) {
            return jdbc.queryForObject("""
                    SELECT COUNT(*) FROM occupancy_prediction
                    WHERE zone_id = ? AND model_version = ?
                    """, Integer.class, zoneId, model);
        }

        private double probability(String zoneId, String model) {
            return jdbc.queryForObject("""
                    SELECT probability FROM occupancy_prediction
                    WHERE zone_id = ? AND model_version = ?
                    """, Double.class, zoneId, model);
        }
    }
}
