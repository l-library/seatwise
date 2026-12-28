package com.seatwise.policy;

import static org.hamcrest.Matchers.closeTo;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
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
    private static final LocalDate FROM = LocalDate.of(2026, 12, 1);
    private static final LocalDate TO = LocalDate.of(2026, 12, 2);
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
        jdbc.update("DELETE FROM booking_event");
        jdbc.update("DELETE FROM booking");
        jdbc.update("DELETE FROM seat");
        jdbc.update("DELETE FROM zone");
        jdbc.update("DELETE FROM simulation_report");
        jdbc.update("DELETE FROM policy_version");
        jdbc.update("""
                INSERT INTO policy_version
                    (version, params, status, effective_at, operator, reason)
                VALUES (2, ?, 'ACTIVE', CURRENT_TIMESTAMP, 'system', 'demo')
                """, FULL_POLICY);
        jdbc.update("""
                INSERT INTO simulation_report
                    (simulation_id, baseline_policy_version, candidate_params, window_from,
                     window_to, status, direction_only, results, data_notes, coverage,
                     model_version, created_by)
                VALUES (?, 2, ?, ?, ?, 'DONE', FALSE, ?, ?, ?, ?, 'offline-demo')
                """, "sim_demo_30_60", "{\"grace_period_minutes\":60}",
                Date.valueOf("2025-05-05"), Date.valueOf("2025-06-02"),
                new ObjectMapper().writeValueAsString(java.util.List.of(java.util.Map.of(
                        "key", "waste_seat_minutes", "baseline", 10, "candidate", 9,
                        "delta", -1, "unit", "seat_minutes", "confidence", "MEDIUM"))),
                "[\"legacy demo\"]", 0.999256, "kth-demo-2026w51");
        jdbc.update("INSERT INTO zone (id, name, open_from, open_to, capacity, status) "
                + "VALUES ('zone-a', 'Test Zone', TIME '00:00:00', TIME '23:59:00', 48, 'ACTIVE')");
        for (int seat = 1; seat <= 48; seat++) {
            jdbc.update("""
                    INSERT INTO seat (id, zone_id, label, status)
                    VALUES (?, 'zone-a', ?, 'ACTIVE')
                    """, seat, "A-" + seat);
        }
    }

    @Test
    void emptyHistoryWindowIsEmptyAndRestrictedToAdministrators() throws Exception {
        jdbc.update("DELETE FROM seat");
        jdbc.update("DELETE FROM zone");
        mockMvc.perform(get("/api/v1/admin/simulations/window").header("Authorization", TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.from").isEmpty())
                .andExpect(jsonPath("$.to").isEmpty());
        mockMvc.perform(get("/api/v1/admin/simulations/window")
                        .header("Authorization", "Bearer STUDENT:student"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/admin/simulations")
                        .header("Authorization", "Bearer OPERATOR:operator")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"baseline":"current",
                                 "candidate_params":{"grace_period_minutes":10},
                                 "window":{"from":"2026-12-01","to":"2026-12-02"}}
                                """))
                .andExpect(status().isForbidden());
    }

    @Test
    void replayUsesRecordedBookingEventsAndReReadsLiveHistoryOnRerun() throws Exception {
        seedBooking(1, "reader-a", 1, "2026-12-01 00:00:00",
                "2026-12-01 01:00:00", "FINISHED", "2026-11-30 23:00:00");
        seedEvent(1, "STATE_IN_USE", "2026-12-01 00:15:00");
        seedEvent(1, "STATE_FINISHED", "2026-12-01 01:00:00");

        mockMvc.perform(get("/api/v1/admin/simulations/window").header("Authorization", TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.from").value("2026-12-01"))
                .andExpect(jsonPath("$.to").value("2026-12-02"));
        String request = """
                {"baseline":"current","candidate_params":{"grace_period_minutes":10},
                 "window":{"from":"2026-12-01","to":"2026-12-02"}}
                """;
        mockMvc.perform(post("/api/v1/admin/simulations")
                        .header("Authorization", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("DONE"));
        String firstId = jdbc.queryForObject("SELECT simulation_id FROM simulation_report "
                + "WHERE simulation_id <> 'sim_demo_30_60'", String.class);
        mockMvc.perform(get("/api/v1/admin/simulations/" + firstId)
                        .header("Authorization", TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DONE"))
                .andExpect(jsonPath("$.direction_only").value(false))
                .andExpect(jsonPath("$.model_version").value("booking-replay-v1"))
                .andExpect(jsonPath("$.coverage").value(1.0))
                .andExpect(jsonPath("$.results.length()").value(4))
                .andExpect(jsonPath("$.results[?(@.key=='effective_utilization')].baseline")
                        .value(org.hamcrest.Matchers.contains(closeTo(0.000651, 1e-9))))
                .andExpect(jsonPath("$.results[?(@.key=='missed_check_in_rate')].baseline")
                        .value(org.hamcrest.Matchers.contains(0.0)))
                .andExpect(jsonPath("$.results[?(@.key=='missed_check_in_rate')].candidate")
                        .value(org.hamcrest.Matchers.contains(1.0)));

        seedBooking(2, "reader-b", 2, "2026-12-01 02:00:00",
                "2026-12-01 03:00:00", "FINISHED", "2026-11-30 23:00:00");
        seedEvent(2, "STATE_IN_USE", "2026-12-01 02:00:00");
        seedEvent(2, "STATE_FINISHED", "2026-12-01 03:00:00");
        mockMvc.perform(post("/api/v1/admin/simulations")
                        .header("Authorization", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("DONE"));
        String secondId = jdbc.queryForObject("SELECT simulation_id FROM simulation_report "
                + "WHERE simulation_id NOT IN ('sim_demo_30_60', ?)", String.class, firstId);
        mockMvc.perform(get("/api/v1/admin/simulations/" + secondId)
                        .header("Authorization", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[?(@.key=='missed_check_in_rate')].baseline")
                        .value(org.hamcrest.Matchers.contains(0.0)))
                .andExpect(jsonPath("$.results[?(@.key=='missed_check_in_rate')].candidate")
                        .value(org.hamcrest.Matchers.contains(0.5)));
        mockMvc.perform(get("/api/v1/admin/simulations/sim_demo_30_60")
                        .header("Authorization", TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DONE"));
    }

    @Test
    void emptyHistoryCreatesFailedTaskWithLocalizedReasonAndNoLegacyFallback() throws Exception {
        mockMvc.perform(post("/api/v1/admin/simulations")
                        .header("Authorization", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"baseline":"current",
                                 "candidate_params":{"grace_period_minutes":45},
                                 "window":{"from":"2026-12-01","to":"2026-12-02"}}
                                """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("FAILED"));
        String simulationId = jdbc.queryForObject(
                "SELECT simulation_id FROM simulation_report WHERE status = 'FAILED'",
                String.class);
        mockMvc.perform(get("/api/v1/admin/simulations/" + simulationId)
                        .header("Authorization", TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.results.length()").value(0))
                .andExpect(jsonPath("$.data_notes[0]", containsString("调整日期区间")));
    }

    @Test
    void unsupportedAndInvalidCandidateParametersReturnBadRequest() throws Exception {
        mockMvc.perform(post("/api/v1/admin/simulations")
                        .header("Authorization", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"baseline":"current",
                                 "candidate_params":{"grace_period_minutes":10,
                                                      "credit_threshold":70},
                                 "window":{"from":"2026-12-01","to":"2026-12-02"}}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.detail", containsString("max_booking_minutes.single")))
                .andExpect(jsonPath("$.detail", containsString("max_booking_minutes.daily")));
        mockMvc.perform(post("/api/v1/admin/simulations")
                        .header("Authorization", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"baseline":"current",
                                 "candidate_params":{"away_timeout_minutes":61},
                                 "window":{"from":"2026-12-01","to":"2026-12-02"}}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        mockMvc.perform(post("/api/v1/admin/simulations")
                        .header("Authorization", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"baseline":"current",
                                 "candidate_params":{"grace_period_minutes":45},
                                 "window":{"from":"%s","to":"%s"}}
                                """.formatted(today.minusDays(1), today.plusDays(1))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mockMvc.perform(post("/api/v1/admin/simulations")
                        .header("Authorization", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"baseline":"current",
                                 "candidate_params":{"grace_period_minutes":30},
                                 "window":{"from":"2026-12-01","to":"2026-12-02"}}
                                """))
                .andExpect(status().isBadRequest());
    }

    @Test
    void simulationWritesOnlyItsReportWithoutActivatingPolicyOrChangingBusinessData() throws Exception {
        for (int index = 1; index <= 5; index++) {
            seedBooking(index, "recorded-reader-" + index, index, "2026-12-01 00:00:00",
                    "2026-12-01 01:00:00", "FINISHED", "2026-11-30 23:00:00");
            seedEvent(index, "STATE_IN_USE", "2026-12-01 00:15:00");
            seedEvent(index, "STATE_FINISHED", "2026-12-01 01:00:00");
        }
        Map<String, List<Map<String, Object>>> before = new LinkedHashMap<>();
        for (String table : List.of("booking", "booking_event", "credit_ledger", "waiting_list_entry",
                "policy_version", "seat", "zone")) {
            before.put(table, jdbc.queryForList("SELECT * FROM " + table + " ORDER BY 1"));
        }
        int reportsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM simulation_report", Integer.class);

        mockMvc.perform(post("/api/v1/admin/simulations")
                        .header("Authorization", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"baseline":"current","candidate_params":{"grace_period_minutes":10},
                                 "window":{"from":"2026-12-01","to":"2026-12-02"}}
                                """))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("DONE"));
        String id = jdbc.queryForObject("SELECT simulation_id FROM simulation_report "
                + "WHERE simulation_id <> 'sim_demo_30_60'", String.class);
        mockMvc.perform(get("/api/v1/admin/simulations/" + id).header("Authorization", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[?(@.key=='missed_check_in_rate')].candidate")
                        .value(org.hamcrest.Matchers.contains(1.0)));

        assertEquals(reportsBefore + 1,
                jdbc.queryForObject("SELECT COUNT(*) FROM simulation_report", Integer.class));
        for (Map.Entry<String, List<Map<String, Object>>> entry : before.entrySet()) {
            assertEquals(entry.getValue(), jdbc.queryForList("SELECT * FROM " + entry.getKey() + " ORDER BY 1"),
                    entry.getKey());
        }
    }

    private void seedBooking(long id, String userId, long seatId, String start, String end,
            String state, String createdAt) {
        jdbc.update("""
                INSERT INTO booking
                    (id, user_id, seat_id, slot_start, slot_end, state, policy_version,
                     grace_period_minutes, check_in_deadline, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, 2, 30, ?, ?, ?)
                """, id, userId, seatId, Timestamp.valueOf(start), Timestamp.valueOf(end), state,
                Timestamp.valueOf(Timestamp.valueOf(start).toLocalDateTime().plusMinutes(30)),
                Timestamp.valueOf(createdAt), Timestamp.valueOf(end));
    }

    private void seedEvent(long bookingId, String event, String at) {
        jdbc.update("""
                INSERT INTO booking_event (booking_id, event, actor, at)
                VALUES (?, ?, 'worker', ?)
                """, bookingId, event, Timestamp.valueOf(at));
    }
}
