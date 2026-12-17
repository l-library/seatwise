package com.seatwise.ops;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
        "spring.datasource.url=jdbc:h2:mem:flags-http;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "spring.datasource.password=sa",
        "seatwise.prediction.enabled=false"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class FeatureFlagHttpTest {

    private static final String OPERATOR = "Bearer OPERATOR:ops-1";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM feature_flag");
        jdbc.update("""
                INSERT INTO feature_flag
                    (id, prediction, waitlist, oversell, llm, version, reason, updated_by)
                VALUES (1, TRUE, TRUE, FALSE, FALSE, 1, 'initial', 'system')
                """);
        jdbc.update("DELETE FROM policy_version");
        jdbc.update("""
                INSERT INTO policy_version (version, params, status, effective_at, operator, reason)
                VALUES (2, '{}', 'ACTIVE', CURRENT_TIMESTAMP, 'system', 'demo')
                """);
    }

    @Test
    void patchUpdatesFeatureFlagAndHealthShowsDegradation() throws Exception {
        mockMvc.perform(patch("/api/v1/admin/flags")
                        .header("Authorization", OPERATOR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"feature_flag":{"prediction":false},"reason":"drill"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.feature_flag.prediction").value(false))
                .andExpect(jsonPath("$.feature_flag.waitlist").value(true))
                .andExpect(jsonPath("$.policy_version").value(2));

        mockMvc.perform(get("/api/v1/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DEGRADED"))
                .andExpect(jsonPath("$.degraded[0]").value("PREDICTION_DISABLED"));
    }

    @Test
    void llmAndOversellCannotBeEnabled() throws Exception {
        mockMvc.perform(patch("/api/v1/admin/flags")
                        .header("Authorization", OPERATOR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"feature_flag":{"llm":true},"reason":"try"}
                                """))
                .andExpect(status().isBadRequest());
        mockMvc.perform(patch("/api/v1/admin/flags")
                        .header("Authorization", OPERATOR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"feature_flag":{"oversell":true},"reason":"try"}
                                """))
                .andExpect(status().isBadRequest());
    }
}
