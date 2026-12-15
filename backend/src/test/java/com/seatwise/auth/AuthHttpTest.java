package com.seatwise.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:auth-http;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuthHttpTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    private String username;
    private String userId;

    @BeforeEach
    void resetDatabase() {
        jdbc.update("DELETE FROM auth_session");
        jdbc.update("DELETE FROM auth_user");
        jdbc.update("DELETE FROM audit");
        jdbc.update("DELETE FROM booking_rate_limit_bucket");
        userId = "us_" + UUID.randomUUID().toString().substring(0, 8);
        username = "student-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("""
                INSERT INTO auth_user
                    (id, username, display_name, role, password_hash, failed_attempts)
                VALUES (?, ?, '测试学生', 'STUDENT', ?, 0)
                """, userId, username, PasswordHasher.hash("correct-password"));
    }

    @Test
    void loginStoresOnlyTokenHashAndSessionCanBeReadThenRevoked() throws Exception {
        MvcResult login = mockMvc.perform(post("/api/v1/auth/login")
                        .with(request -> { request.setRemoteAddr("10.0.0.11"); return request; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"%s","password":"correct-password"}
                                """.formatted(username)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.access_token").isNotEmpty())
                .andExpect(jsonPath("$.expires_at").isNotEmpty())
                .andExpect(jsonPath("$.role").value("STUDENT"))
                .andExpect(jsonPath("$.user.display_name").value("测试学生"))
                .andExpect(jsonPath("$.user.credit_score").value(100))
                .andReturn();
        String token = com.jayway.jsonpath.JsonPath.read(
                login.getResponse().getContentAsString(), "$.access_token");
        assertTrue(token.length() >= 40);
        String storedHash = jdbc.queryForObject(
                "SELECT token_hash FROM auth_session WHERE user_id = ?", String.class, userId);
        assertEquals(AuthService.tokenHash(token), storedHash);
        assertNotEquals(token, storedHash);

        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.id").value(userId))
                .andExpect(jsonPath("$.role").value("STUDENT"));

        mockMvc.perform(post("/api/v1/auth/logout").header("Authorization", "Bearer " + token))
                .andExpect(status().isNoContent());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM auth_session WHERE user_id = ?", Integer.class, userId));
        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
    }

    @Test
    void fifthWrongPasswordLocksAccountEvenWhenTheNextPasswordIsCorrect() throws Exception {
        for (int attempt = 1; attempt <= 4; attempt++) {
            login("10.0.0.12", "wrong-password")
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        }
        login("10.0.0.12", "wrong-password")
                .andExpect(status().isLocked())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("ACCOUNT_LOCKED"));
        login("10.0.0.14", "correct-password")
                .andExpect(status().isLocked())
                .andExpect(jsonPath("$.code").value("ACCOUNT_LOCKED"));
    }

    @Test
    void sixthAttemptInOneMinuteIsRateLimitedByIp() throws Exception {
        for (int attempt = 1; attempt <= 4; attempt++) {
            login("10.0.0.13", "wrong-password")
                    .andExpect(status().isUnauthorized());
        }
        login("10.0.0.13", "wrong-password")
                .andExpect(status().isLocked());
        login("10.0.0.13", "wrong-password")
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.retry_after_seconds").isNumber());
    }

    private org.springframework.test.web.servlet.ResultActions login(String remote, String password)
            throws Exception {
        return mockMvc.perform(post("/api/v1/auth/login")
                .with(request -> { request.setRemoteAddr(remote); return request; })
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"username":"%s","password":"%s"}
                        """.formatted(username, password)));
    }
}
