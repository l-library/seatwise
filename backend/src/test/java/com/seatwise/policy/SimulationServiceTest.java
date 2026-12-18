package com.seatwise.policy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.seatwise.common.ProblemException;
import com.seatwise.prediction.PredictionProperties;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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
    private static final LocalDate FROM = LocalDate.of(2025, 5, 5);
    private static final LocalDate TO = LocalDate.of(2025, 6, 2);

    @Test
    void acceptsArbitrarySupportedCandidateValuesAndMergesIntoBaseline() {
        Fixture fixture = fixture();
        when(fixture.engine.simulate(any(), any(), any(), any()))
                .thenReturn(Optional.of(run(0.5, "booking-replay-v1")));

        SimulationService.Accepted accepted = fixture.service.create(request(
                Map.of("grace_period_minutes", 10, "away_timeout_minutes", 20,
                        "max_booking_minutes", Map.of("single", 60, "daily", 120))), "admin-1");

        assertEquals("DONE", accepted.status());
        ArgumentCaptor<OnlineSimulationEngine.ReplayPolicy> baseline =
                ArgumentCaptor.forClass(OnlineSimulationEngine.ReplayPolicy.class);
        ArgumentCaptor<OnlineSimulationEngine.ReplayPolicy> candidate =
                ArgumentCaptor.forClass(OnlineSimulationEngine.ReplayPolicy.class);
        verify(fixture.engine).simulate(eq(FROM), eq(TO), baseline.capture(), candidate.capture());
        assertEquals(new OnlineSimulationEngine.ReplayPolicy(30, 30, 240, 480),
                baseline.getValue());
        assertEquals(new OnlineSimulationEngine.ReplayPolicy(10, 20, 60, 120),
                candidate.getValue());

        Map<String, Object> report = fixture.service.get(accepted.simulationId());
        assertEquals("DONE", report.get("status"));
        assertEquals(4, ((List<?>) report.get("results")).size());
        assertEquals(0.5, report.get("coverage"));
        assertEquals("booking-replay-v1", report.get("model_version"));
        @SuppressWarnings("unchecked")
        Map<String, Object> storedCandidate = (Map<String, Object>) report.get("candidate");
        assertEquals(Map.of("grace_period_minutes", 10, "away_timeout_minutes", 20,
                "max_booking_minutes", Map.of("single", 60, "daily", 120)),
                storedCandidate.get("params"));
    }

    @Test
    void acceptsPartialMaxBookingOverrideAndKeepsOtherBaselineLimits() {
        Fixture fixture = fixture();
        when(fixture.engine.simulate(any(), any(), any(), any()))
                .thenReturn(Optional.of(run(1.0, "booking-replay-v1")));

        fixture.service.create(request(Map.of("max_booking_minutes", Map.of("daily", 360))),
                "admin-1");

        ArgumentCaptor<OnlineSimulationEngine.ReplayPolicy> candidate =
                ArgumentCaptor.forClass(OnlineSimulationEngine.ReplayPolicy.class);
        verify(fixture.engine).simulate(eq(FROM), eq(TO), any(), candidate.capture());
        assertEquals(new OnlineSimulationEngine.ReplayPolicy(30, 30, 240, 360),
                candidate.getValue());
    }

    @Test
    void acceptsGraceChangesOtherThanThirtyToSixty() {
        for (int grace : List.of(5, 10, 45, 60)) {
            Fixture fixture = fixture();
            when(fixture.engine.simulate(any(), any(), any(), any()))
                    .thenReturn(Optional.of(run(1.0, "booking-replay-v1")));

            SimulationService.Accepted accepted = fixture.service.create(
                    request(Map.of("grace_period_minutes", grace)), "admin-1");
            assertEquals("DONE", accepted.status(), "grace " + grace);
        }
    }

    @Test
    void rejectsUnsupportedCandidateKeysWithSupportedNames() {
        Fixture fixture = fixture();
        for (Map<String, Object> candidate : List.of(
                Map.<String, Object>of("credit_threshold", 70),
                Map.<String, Object>of("peak_rotation_interval_minutes", 60),
                Map.<String, Object>of("max_booking_minutes",
                        Map.of("peak_rotation_interval_minutes", 60)))) {
            ProblemException error = assertThrows(ProblemException.class,
                    () -> fixture.service.create(request(candidate), "admin-1"));
            assertEquals(HttpStatus.BAD_REQUEST, error.status());
            assertEquals("VALIDATION_FAILED", error.code());
            assertTrue(error.getMessage().contains(
                    "grace_period_minutes、away_timeout_minutes、max_booking_minutes.single、"
                            + "max_booking_minutes.daily"), error.getMessage());
        }
        assertEquals(1, fixture.jdbc.queryForObject(
                "SELECT COUNT(*) FROM simulation_report", Integer.class));
    }

    @Test
    void rejectsOutOfRangeFractionalOrNoChangeCandidates() {
        Fixture fixture = fixture();
        List<Map<String, Object>> invalid = List.of(
                Map.of("grace_period_minutes", 4),
                Map.of("grace_period_minutes", 61),
                Map.of("away_timeout_minutes", 4),
                Map.of("away_timeout_minutes", 61),
                Map.of("max_booking_minutes", Map.of("single", 29)),
                Map.of("max_booking_minutes", Map.of("single", 241)),
                Map.of("max_booking_minutes", Map.of("daily", 59)),
                Map.of("max_booking_minutes", Map.of("daily", 721)),
                Map.of("grace_period_minutes", 30.5),
                Map.of("away_timeout_minutes", "20"),
                Map.of("max_booking_minutes", Map.of("single", 60.5)),
                Map.of("grace_period_minutes", 30),
                Map.of("max_booking_minutes", Map.of("daily", 480)));
        for (Map<String, Object> candidate : invalid) {
            ProblemException error = assertThrows(ProblemException.class,
                    () -> fixture.service.create(request(candidate), "admin-1"),
                    candidate.toString());
            assertEquals(HttpStatus.BAD_REQUEST, error.status(), candidate.toString());
        }
        ProblemException empty = assertThrows(ProblemException.class,
                () -> fixture.service.create(request(Map.of()), "admin-1"));
        assertEquals(HttpStatus.BAD_REQUEST, empty.status());
        assertEquals(1, fixture.jdbc.queryForObject(
                "SELECT COUNT(*) FROM simulation_report", Integer.class));
    }

    @Test
    void emptyHistoryCreatesFailedTaskAndNeverReturnsLegacyReport() {
        Fixture fixture = fixture();
        SimulationService.Accepted accepted = fixture.service.create(
                request(Map.of("grace_period_minutes", 10)), "admin-1");

        assertNotEquals("sim_demo_30_60", accepted.simulationId());
        assertEquals("FAILED", accepted.status());
        Map<String, Object> report = fixture.service.get(accepted.simulationId());
        assertEquals("FAILED", report.get("status"));
        assertTrue(((List<?>) report.get("results")).isEmpty());
        List<?> notes = (List<?>) report.get("data_notes");
        assertTrue(notes.getFirst().toString().contains("调整日期区间"));
        assertEquals("DONE", fixture.service.get("sim_demo_30_60").get("status"));
    }

    @Test
    void repeatedRequestReadsEngineAgainRatherThanCachingResult() {
        Fixture fixture = fixture();
        when(fixture.engine.simulate(any(), any(), any(), any()))
                .thenReturn(Optional.of(run(0.5, "booking-replay-v1")))
                .thenReturn(Optional.of(run(1.0, "booking-replay-v1")));
        SimulationService.CreateRequest request = request(Map.of("grace_period_minutes", 45));

        SimulationService.Accepted first = fixture.service.create(request, "admin-1");
        SimulationService.Accepted second = fixture.service.create(request, "admin-1");

        assertNotEquals(first.simulationId(), second.simulationId());
        assertEquals(0.5, fixture.service.get(first.simulationId()).get("coverage"));
        assertEquals(1.0, fixture.service.get(second.simulationId()).get("coverage"));
        verify(fixture.engine, times(2)).simulate(eq(FROM), eq(TO), any(), any());
    }

    @Test
    void enforcesUtcWindowBoundsAndMaximumSpan() {
        Fixture fixture = fixture();
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        ProblemException future = assertThrows(ProblemException.class,
                () -> fixture.service.create(new SimulationService.CreateRequest(
                        Map.of("grace_period_minutes", 45), "current",
                        new SimulationService.Window(today.toString(),
                                today.plusDays(1).toString())), "admin-1"));
        assertEquals(HttpStatus.BAD_REQUEST, future.status());

        ProblemException tooLong = assertThrows(ProblemException.class,
                () -> fixture.service.create(new SimulationService.CreateRequest(
                        Map.of("grace_period_minutes", 45), "current",
                        new SimulationService.Window(today.minusDays(94).toString(),
                                today.toString())), "admin-1"));
        assertEquals(HttpStatus.BAD_REQUEST, tooLong.status());

        SimulationService.Accepted todayEnd = fixture.service.create(
                new SimulationService.CreateRequest(Map.of("grace_period_minutes", 45),
                        "current", new SimulationService.Window(today.minusDays(1).toString(),
                                today.toString())), "admin-1");
        assertEquals("FAILED", todayEnd.status());
    }

    @Test
    void attributionStillReadsPreservedLegacyReport() {
        Fixture fixture = fixture();
        AttributionService attribution = new AttributionService(
                new PolicyRepository(fixture.jdbc()), new SimulationRepository(fixture.jdbc()),
                new ObjectMapper());

        Map<String, Object> result = attribution.attribution(
                2, FROM, TO);

        assertEquals("before_after", result.get("method"));
        assertEquals(false, result.get("causal_claim"));
        assertEquals("sim_demo_30_60", result.get("simulation_id"));
        List<?> rows = (List<?>) result.get("rows");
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

        ProblemException partial = assertThrows(ProblemException.class,
                () -> attribution.attribution(2, FROM, null));
        assertEquals(HttpStatus.BAD_REQUEST, partial.status());
        ProblemException reversed = assertThrows(ProblemException.class,
                () -> attribution.attribution(2, TO, FROM));
        assertEquals(HttpStatus.BAD_REQUEST, reversed.status());
    }

    private static SimulationService.CreateRequest request(Map<String, Object> candidate) {
        return new SimulationService.CreateRequest(candidate, "current",
                new SimulationService.Window(FROM.toString(), TO.toString()));
    }

    private static OnlineSimulationEngine.Run run(double coverage, String modelVersion) {
        List<OnlineSimulationEngine.ResultRow> rows = List.of(
                new OnlineSimulationEngine.ResultRow("effective_utilization", 0.5, 0.4, -0.1,
                        "ratio"),
                new OnlineSimulationEngine.ResultRow("waste_seat_minutes", 10.0, 12.0, 2.0,
                        "seat_minutes"),
                new OnlineSimulationEngine.ResultRow("missed_check_in_rate", 0.0, 0.1, 0.1,
                        "ratio"),
                new OnlineSimulationEngine.ResultRow("rejected_booking_rate", 0.0, 0.0, 0.0,
                        "ratio"));
        return new OnlineSimulationEngine.Run(rows, coverage, false,
                List.of("重放已记录的历史预约与使用事件。"), modelVersion, 1, 2, 1);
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
                VALUES (2, ?, 'ACTIVE', CURRENT_TIMESTAMP, 'system', 'demo')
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
                """, "sim_demo_30_60", "{\"grace_period_minutes\":60}", resultsJson);
        PredictionProperties properties = new PredictionProperties();
        properties.setReadonlyUrl(url);
        properties.setReadonlyUsername("sa");
        properties.setReadonlyPassword("sa");
        ObjectMapper mapper = new ObjectMapper();
        OnlineSimulationEngine engine = mock(OnlineSimulationEngine.class);
        when(engine.simulate(any(), any(), any(), any())).thenReturn(Optional.empty());
        SimulationService service = new SimulationService(
                new PolicyRepository(jdbc), new SimulationRepository(jdbc),
                new SimulationReportWriter(properties), engine, mapper);
        return new Fixture(jdbc, engine, service);
    }

    private record Fixture(JdbcTemplate jdbc, OnlineSimulationEngine engine,
            SimulationService service) {
    }
}
