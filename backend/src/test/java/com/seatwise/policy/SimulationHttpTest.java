package com.seatwise.policy;

import static org.hamcrest.Matchers.lessThan;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Date;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:simulation-http;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "spring.datasource.password=sa",
        "seatwise.prediction.enabled=false",
        "seatwise.prediction.readonly-url=jdbc:h2:mem:simulation-http;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "seatwise.prediction.readonly-username=sa",
        "seatwise.prediction.readonly-password=sa"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class SimulationHttpTest {

    private static final String TOKEN = "Bearer ADMIN:admin-1";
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

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("DELETE FROM simulation_report");
        jdbc.update("DELETE FROM simulation_history_log");
        jdbc.update("DELETE FROM policy_version");
        jdbc.update("""
                INSERT INTO policy_version
                    (version, params, status, effective_at, operator, reason)
                VALUES (2, ?, 'ACTIVE', CURRENT_TIMESTAMP, 'system', 'demo')
                """, FULL_POLICY);
        Map<?, ?> report = new ObjectMapper().readValue(
                Files.readString(Path.of("../ml/artifacts/kth_30_60_simulation.json")), Map.class);
        jdbc.update("""
                INSERT INTO simulation_report
                    (simulation_id, baseline_policy_version, candidate_params, window_from,
                     window_to, status, direction_only, results, data_notes, coverage,
                     model_version, created_by)
                VALUES (?, 2, ?, ?, ?, 'DONE', FALSE, ?, ?, ?, ?, 'offline-demo')
                """, "sim_demo_30_60", "{\"grace_period_minutes\":60}",
                Date.valueOf("2025-05-05"), Date.valueOf("2025-06-02"),
                new ObjectMapper().writeValueAsString(report.get("results")),
                new ObjectMapper().writeValueAsString(report.get("data_notes")),
                report.get("coverage"), report.get("model_version"));
    }

    @Test
    void legacyDemoDatesRunReplayAndExposeAvailableHistory() throws Exception {
        jdbc.update("""
                INSERT INTO simulation_history_log
                    (slot_start, zone_id, capacity, occupied, sample_count, source)
                VALUES (TIMESTAMP '2025-05-05 10:00:00', 'KTH Library', 100, 50, 5, 'CAMPUS')
                """);
        mockMvc.perform(get("/api/v1/admin/simulations/window").header("Authorization", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.from").value("2025-05-05"))
                .andExpect(jsonPath("$.to").value("2025-05-06"));
        mockMvc.perform(post("/api/v1/admin/simulations")
                        .header("Authorization", TOKEN).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"baseline":"current","candidate_params":{"grace_period_minutes":60},
                                 "window":{"from":"2025-05-05","to":"2025-06-02"}}
                                """))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("DONE"));
        String id = jdbc.queryForObject("SELECT simulation_id FROM simulation_report "
                + "WHERE simulation_id <> 'sim_demo_30_60'", String.class);
        mockMvc.perform(get("/api/v1/admin/simulations/" + id).header("Authorization", TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.results.length()").value(4))
                .andExpect(jsonPath("$.direction_only").value(true));
    }

    @Test
    void historyWindowIsEmptyAndRestrictedToAdministrators() throws Exception {
        mockMvc.perform(get("/api/v1/admin/simulations/window").header("Authorization", TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.from").isEmpty())
                .andExpect(jsonPath("$.to").isEmpty());
        mockMvc.perform(get("/api/v1/admin/simulations/window")
                        .header("Authorization", "Bearer STUDENT:student"))
                .andExpect(status().isForbidden());
    }

    @Test
    void unsupportedCandidateReturnsBadRequest() throws Exception {
        mockMvc.perform(post("/api/v1/admin/simulations")
                        .header("Authorization", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"baseline":"current",
                                 "candidate_params":{"grace_period_minutes":45},
                                 "window":{"from":"2025-05-05","to":"2025-06-02"}}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void unknownCandidateKeyReturnsBadRequest() throws Exception {
        mockMvc.perform(post("/api/v1/admin/simulations")
                        .header("Authorization", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"baseline":"current",
                                 "candidate_params":{"grace_period_minutes":60,
                                                      "away_timeout_minutes":20},
                                 "window":{"from":"2025-05-05","to":"2025-06-01"}}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void validOnlineRequestWithoutLogsCreatesFailedTask() throws Exception {
        mockMvc.perform(post("/api/v1/admin/simulations")
                        .header("Authorization", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"baseline":"current",
                                 "candidate_params":{"grace_period_minutes":60},
                                 "window":{"from":"2025-05-05","to":"2025-06-01"}}
                                """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("FAILED"));

        String simulationId = jdbc.queryForObject(
                "SELECT simulation_id FROM simulation_report WHERE status = 'FAILED'",
                String.class);
        mockMvc.perform(get("/api/v1/admin/simulations/" + simulationId)
                        .header("Authorization", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.results.length()").value(0));
    }

    @Test
    void supportedCandidateRunsOnlineReplayWhenKthFakeLogsExist() throws Exception {
        jdbc.update("""
                INSERT INTO simulation_history_log
                    (slot_start, zone_id, capacity, occupied, sample_count, source)
                VALUES (TIMESTAMP '2025-05-05 10:00:00', 'KTH Library',
                        100.0, 50.0, 1, 'KTH_FAKE')
                """);

        mockMvc.perform(post("/api/v1/admin/simulations")
                        .header("Authorization", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"baseline":"current",
                                 "candidate_params":{"grace_period_minutes":60},
                                 "window":{"from":"2025-05-05","to":"2025-06-01"}}
                                """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("DONE"));

        String simulationId = jdbc.queryForObject(
                "SELECT simulation_id FROM simulation_report WHERE status = 'DONE' "
                        + "AND simulation_id <> 'sim_demo_30_60'", String.class);
        mockMvc.perform(get("/api/v1/admin/simulations/" + simulationId)
                        .header("Authorization", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DONE"))
                .andExpect(jsonPath("$.results.length()").value(4))
                .andExpect(jsonPath("$.direction_only").value(true))
                .andExpect(jsonPath("$.results[1].delta").value(lessThan(0.0)));
    }
}
