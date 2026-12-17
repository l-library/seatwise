package com.seatwise.prediction;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:drift-http;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "spring.datasource.password=sa",
        "seatwise.prediction.enabled=false",
        "seatwise.prediction.readonly-url=jdbc:h2:mem:drift-http;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "seatwise.prediction.readonly-username=sa",
        "seatwise.prediction.readonly-password=sa"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class DriftHttpTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void operatorReadsStructuredDriftReport() throws Exception {
        mockMvc.perform(get("/api/v1/admin/drift")
                        .header("Authorization", "Bearer OPERATOR:ops-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.generated_at").isString())
                .andExpect(jsonPath("$.rolling_mae[0].family").value("OCCUPANCY"))
                .andExpect(jsonPath("$.rolling_mae[0].status").isString())
                .andExpect(jsonPath("$.share_shift[0].group_type").value("zone"))
                .andExpect(jsonPath("$.share_shift[0].proxy_metric").value(true))
                .andExpect(jsonPath("$.port_health[0].port").value("kth_term_calendar"))
                .andExpect(jsonPath("$.triggered").isArray());
    }

    @Test
    void nonOperatorRolesAreForbidden() throws Exception {
        mockMvc.perform(get("/api/v1/admin/drift")
                        .header("Authorization", "Bearer ADMIN:admin-1"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/admin/drift")
                        .header("Authorization", "Bearer STUDENT:student-1"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/admin/drift"))
                .andExpect(status().isUnauthorized());
    }
}
