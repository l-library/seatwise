package com.seatwise.policy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.seatwise.prediction.PredictionProperties;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.ObjectMapper;

class SimulationServiceTest {

    private static final String FULL_POLICY = """
            {"grace_period_minutes":30,"away_timeout_minutes":30,
             "max_booking_minutes":{"single":240,"daily":480},"credit_threshold":60,
             "oversell_ratio_max":0.05,"waitlist_capacity_per_slot":20,
             "waitlist_confirm_timeout_minutes":10,
             "credit_priority_tiers":[{"min_score":95,"advance_booking_hours":72},
             {"min_score":85,"advance_booking_hours":48}],
             "peak_rotation_interval_minutes":120,
             "credit_rule_deltas":{"R_NO_SHOW":-5,"R_AWAY_TIMEOUT":-2,
             "R_CHECK_OUT":1,"R_SESSION_END":0,"R_USER_CANCEL":0}}
            """;

    @Test
    void exactDemoRequestReturnsStoredThirtySixtyReport() {
        Fixture fixture = fixture();
        SimulationService.Accepted accepted = fixture.service.create(new SimulationService.CreateRequest(
                Map.of("grace_period_minutes", 60), "current",
                new SimulationService.Window("2025-05-05", "2025-06-02")), "admin-1");

        assertEquals(SimulationService.DEMO_ID, accepted.simulationId());
        assertEquals("DONE", accepted.status());
        Map<String, Object> report = fixture.service.get(SimulationService.DEMO_ID);
        assertEquals("DONE", report.get("status"));
        Map<?, ?> baseline = (Map<?, ?>) report.get("baseline");
        assertEquals(2, baseline.get("policy_version"));
        assertEquals(30, ((Map<?, ?>) baseline.get("params")).get("grace_period_minutes"));
        assertFalse((Boolean) report.get("direction_only"));
    }

    @Test
    void unsupportedCandidateReturnsBadRequest() {
        Fixture fixture = fixture();
        var error = assertThrows(com.seatwise.common.ProblemException.class, () ->
                fixture.service.create(new SimulationService.CreateRequest(
                        Map.of("grace_period_minutes", 45), "current",
                        new SimulationService.Window("2025-05-05", "2025-06-02")), "admin-1"));

        assertEquals(HttpStatus.BAD_REQUEST, error.status());
        assertEquals(1, fixture.jdbc.queryForObject(
                "SELECT COUNT(*) FROM simulation_report", Integer.class));
    }

    @Test
    void validOnlineRequestWithoutLogsCreatesFailedTask() {
        Fixture fixture = fixture();
        SimulationService.Accepted accepted = fixture.service.create(
                new SimulationService.CreateRequest(
                        Map.of("grace_period_minutes", 60), "current",
                        new SimulationService.Window("2025-05-05", "2025-06-01")), "admin-1");

        assertEquals("FAILED", accepted.status());
        Map<String, Object> report = fixture.service.get(accepted.simulationId());
        assertEquals("FAILED", report.get("status"));
        assertTrue(((java.util.List<?>) report.get("results")).isEmpty());
    }

    @Test
    void attributionReturnsDirectionalBeforeAfterRows() {
        Fixture fixture = fixture();
        AttributionService attribution = new AttributionService(
                new PolicyRepository(fixture.jdbc()), new SimulationRepository(fixture.jdbc()),
                new ObjectMapper());

        Map<String, Object> result = attribution.attribution(
                2, LocalDate.of(2025, 5, 5), LocalDate.of(2025, 6, 2));

        assertEquals("before_after", result.get("method"));
        assertEquals(false, result.get("causal_claim"));
        assertEquals("sim_demo_30_60", result.get("simulation_id"));
        java.util.List<?> rows = (java.util.List<?>) result.get("rows");
        assertEquals(1, rows.size());
        Map<?, ?> row = (Map<?, ?>) rows.get(0);
        assertEquals(10, row.get("before"));
        assertEquals(9, row.get("after"));
    }

    @Test
    void attributionRequiresPairedOrderedWindow() {
        Fixture fixture = fixture();
        AttributionService attribution = new AttributionService(
                new PolicyRepository(fixture.jdbc()), new SimulationRepository(fixture.jdbc()),
                new ObjectMapper());

        var partial = assertThrows(com.seatwise.common.ProblemException.class,
                () -> attribution.attribution(2, LocalDate.of(2025, 5, 5), null));
        assertEquals(HttpStatus.BAD_REQUEST, partial.status());
        var reversed = assertThrows(com.seatwise.common.ProblemException.class,
                () -> attribution.attribution(2, LocalDate.of(2025, 6, 2),
                        LocalDate.of(2025, 5, 5)));
        assertEquals(HttpStatus.BAD_REQUEST, reversed.status());
    }

    private static Fixture fixture() {
        String url = "jdbc:h2:mem:simulation-" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000";
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, "sa", "sa");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE policy_version (
                    version INT PRIMARY KEY,
                    params CLOB NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    effective_at TIMESTAMP,
                    operator VARCHAR(64) NOT NULL,
                    reason VARCHAR(500) NOT NULL,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.update("""
                INSERT INTO policy_version (version, params, status, effective_at, operator, reason)
                VALUES (2, ?, 'ACTIVE', CURRENT_TIMESTAMP, 'system', 'demo');
                """, FULL_POLICY);
        jdbc.execute("""
                CREATE TABLE simulation_report (
                    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                    simulation_id VARCHAR(32) NOT NULL,
                    baseline_policy_version INT NOT NULL,
                    candidate_params CLOB NOT NULL,
                    window_from DATE NOT NULL,
                    window_to DATE NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    direction_only BOOLEAN NOT NULL,
                    results CLOB,
                    data_notes CLOB,
                    coverage DOUBLE,
                    model_version VARCHAR(32),
                    created_by VARCHAR(32) NOT NULL,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        String resultsJson = "[{\"key\":\"waste_seat_minutes\",\"baseline\":10,"
                + "\"candidate\":9,\"delta\":-1,\"unit\":\"seat_minutes\","
                + "\"confidence\":\"MEDIUM\"}]";
        jdbc.update("""
                INSERT INTO simulation_report
                    (simulation_id, baseline_policy_version, candidate_params, window_from,
                     window_to, status, direction_only, results, data_notes, coverage,
                     model_version, created_by)
                VALUES (?, 2, ?, DATE '2025-05-05', DATE '2025-06-02', 'DONE', FALSE, ?,
                        '["demo"]', 0.999256, 'kth-demo-2026w51', 'offline-demo')
                """, SimulationService.DEMO_ID, "{\"grace_period_minutes\":60}", resultsJson);
        PredictionProperties properties = new PredictionProperties();
        properties.setReadonlyUrl(url);
        properties.setReadonlyUsername("sa");
        properties.setReadonlyPassword("sa");
        ObjectMapper mapper = new ObjectMapper();
        OnlineSimulationEngine engine = mock(OnlineSimulationEngine.class);
        when(engine.simulate(any(), any(), anyInt(), anyInt())).thenReturn(Optional.empty());
        SimulationService service = new SimulationService(
                new PolicyRepository(jdbc), new SimulationRepository(jdbc),
                new SimulationReportWriter(properties), engine, mapper);
        return new Fixture(jdbc, service);
    }

    private record Fixture(JdbcTemplate jdbc, SimulationService service) {
    }
}
