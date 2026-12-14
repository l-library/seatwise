package com.seatwise.prediction;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:model-admin;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "seatwise.prediction.enabled=false"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ModelAdminHttpTest {

    private static final String OPERATOR = "Bearer OPERATOR:ops-user";
    private static final String STUDENT = "Bearer STUDENT:student-user";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PredictionScorer scorer;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM model_version WHERE model_version = ?", "d2-2026w49");
        jdbc.update("DELETE FROM model_version WHERE model_version = ?", "d2-2026w48");
        jdbc.update("""
                INSERT INTO model_version
                    (model_version, family, status, trained_from, trained_to, metrics, gates, artifact_file)
                VALUES (?, ?, 'CANDIDATE', ?, ?, ?, ?, ?)
                """, "d2-2026w49", "FIND_SEAT", LocalDate.parse("2024-12-09"),
                LocalDate.parse("2025-05-18"), "{\"coverage\":1.0}",
                "{\"g2\":\"PASS\",\"g3\":\"PASS\"}", "d2-find-seat.onnx");
        jdbc.update("""
                INSERT INTO model_version
                    (model_version, family, status, trained_from, trained_to, metrics, gates, artifact_file)
                VALUES (?, ?, 'CANDIDATE', ?, ?, ?, ?, ?)
                """, "d2-2026w48", "FIND_SEAT", LocalDate.parse("2024-12-09"),
                LocalDate.parse("2025-05-18"), "{\"coverage\":1.0}",
                "{\"g2\":\"FAIL\",\"g3\":\"PASS\"}", "d2-find-seat.onnx");
    }

    @AfterEach
    void resetActiveFindSeat() {
        jdbc.update("UPDATE model_version SET status = 'ROLLED_BACK'"
                + " WHERE family = 'FIND_SEAT' AND status = 'ACTIVE'");
        jdbc.update("UPDATE model_version SET status = 'ACTIVE'"
                + " WHERE model_version = 'd2-2026w50-test'");
    }

    @Test
    void activeTestVersionArtifactIsLoaded() {
        String active = jdbc.queryForObject(
                "SELECT model_version FROM model_version WHERE family = 'FIND_SEAT'"
                        + " AND status = 'ACTIVE'", String.class);
        assertTrue("d2-2026w50-test".equals(active));
        assertTrue(scorer.available("d2-find-seat-test.onnx"));
    }

    @Test
    void inactiveBaseVersionCanBeActivatedAndItsArtifactIsLoaded() throws Exception {
        assertTrue(scorer.available("d2-find-seat.onnx"));
        mockMvc.perform(post("/api/v1/admin/models/d2-2026w50/activate")
                        .header("Authorization", OPERATOR)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"base comparison version\",\"confirm\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model_version").value("d2-2026w50"))
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        assertTrue(scorer.available("d2-find-seat.onnx"));
    }

    @Test
    void modelListRequiresOperatorAndReturnsSeedFamilies() throws Exception {
        mockMvc.perform(get("/api/v1/admin/models").header("Authorization", STUDENT))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/admin/models").header("Authorization", OPERATOR))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(org.hamcrest.Matchers.greaterThanOrEqualTo(3)))
                .andExpect(jsonPath("$.items[0].model_version").exists())
                .andExpect(jsonPath("$.items[0].metrics").isMap())
                .andExpect(jsonPath("$.items[0].gates").isMap());
    }

    @Test
    void operatorCanActivateCandidateAndReplaySameKey() throws Exception {
        String key = UUID.randomUUID().toString();
        String body = "{\"reason\":\"test candidate\",\"confirm\":true}";
        mockMvc.perform(post("/api/v1/admin/models/d2-2026w49/activate")
                        .header("Authorization", OPERATOR)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model_version").value("d2-2026w49"))
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        mockMvc.perform(post("/api/v1/admin/models/d2-2026w49/activate")
                        .header("Authorization", OPERATOR)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replay", "true"))
                .andExpect(jsonPath("$.model_version").value("d2-2026w49"));
    }

    @Test
    void failedGateCannotActivate() throws Exception {
        mockMvc.perform(post("/api/v1/admin/models/d2-2026w48/activate")
                        .header("Authorization", OPERATOR)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"should fail\",\"confirm\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void missingConfirmationIsRejected() throws Exception {
        mockMvc.perform(post("/api/v1/admin/models/d2-2026w49/activate")
                        .header("Authorization", OPERATOR)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"no confirm\",\"confirm\":false}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CONFIRMATION_REQUIRED"));
    }
}
