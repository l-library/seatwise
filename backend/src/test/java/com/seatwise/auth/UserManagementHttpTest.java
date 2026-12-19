package com.seatwise.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:user-management;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "seatwise.auth.legacy-token-enabled=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UserManagementHttpTest {

    private static final String PASSWORD = "student-password-123";
    private static final String CREATE = """
            {"username":" New.Student ","display_name":" 新同学 ","password":"student-password-123",
             "role":"ADMIN"}
            """;

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate jdbc;
    private String admin;

    @BeforeEach
    void reset() throws Exception {
        for (String table : new String[] {"auth_session", "auth_user", "audit", "idempotency",
                "idempotency_lock", "booking_rate_limit_bucket", "credit_ledger", "booking_event",
                "booking", "waiting_list_entry", "seat", "zone"}) {
            jdbc.update("DELETE FROM " + table);
        }
        addUser("admin", "ADMIN");
        addUser("student", "STUDENT");
        addUser("operator", "OPERATOR");
        admin = login("admin");
    }

    @Test
    void allEndpointsRequireAdminAndListOmitsCredentials() throws Exception {
        mvc.perform(get("/api/v1/admin/users")).andExpect(status().isUnauthorized());
        for (String username : new String[] {"student", "operator"}) {
            String token = login(username);
            mvc.perform(get("/api/v1/admin/users").header("Authorization", "Bearer " + token))
                    .andExpect(status().isForbidden());
            create(token, key(), CREATE).andExpect(status().isForbidden());
            change(token, "student", false, key()).andExpect(status().isForbidden());
        }
        mvc.perform(get("/api/v1/admin/users").header("Authorization", "Bearer " + admin)
                        .param("page", "0").param("size", "2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].username").value("admin"))
                .andExpect(jsonPath("$.items[0].enabled").value(true))
                .andExpect(jsonPath("$.items[0].password_hash").doesNotExist());
        mvc.perform(get("/api/v1/admin/users").header("Authorization", "Bearer " + admin)
                        .param("page", "-1"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void createsOnlyStudentAndReplaysWithoutPersistingPlaintextPassword() throws Exception {
        String key = key();
        String first = create(admin, key, CREATE).andExpect(status().isCreated())
                .andExpect(jsonPath("$.username").value("new.student"))
                .andExpect(jsonPath("$.display_name").value("新同学"))
                .andExpect(jsonPath("$.role").value("STUDENT"))
                .andExpect(jsonPath("$.enabled").value(true))
                .andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(first, "$.id");
        String hash = jdbc.queryForObject("SELECT password_hash FROM auth_user WHERE id = ?", String.class, id);
        assertTrue(PasswordHasher.verify(PASSWORD, hash));
        assertFalse(first.contains(PASSWORD));
        create(admin, key, CREATE).andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replay", "true"));
        create(admin, key, CREATE.replace(PASSWORD, "another-password-123"))
                .andExpect(status().isBadRequest());
        create(admin, key, CREATE.replace("新同学", "另一同学"))
                .andExpect(status().isBadRequest());
        create(admin, key(), CREATE).andExpect(status().isBadRequest());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM audit WHERE action = 'CREATE_USER'", Integer.class));
        String audit = jdbc.queryForObject("SELECT payload FROM audit WHERE action = 'CREATE_USER'", String.class);
        assertFalse(audit.contains(PASSWORD));
        assertFalse(audit.contains(hash));
        assertFalse(jdbc.queryForObject("SELECT response_body FROM idempotency WHERE client_key = ?",
                String.class, key).contains(PASSWORD));
        login("NEW.STUDENT");
        addUser("admin2", "ADMIN");
        create(login("admin2"), key, CREATE).andExpect(status().isForbidden());
    }

    @Test
    void rejectsInvalidCreationAndMissingKeys() throws Exception {
        for (String body : new String[] {CREATE.replace("New.Student", "bad account"),
                CREATE.replace(PASSWORD, "short"), CREATE.replace(" 新同学 ", " "),
                CREATE.replace("New.Student", "x".repeat(65)), "null"}) {
            create(admin, key(), body).andExpect(status().isBadRequest());
        }
        create(admin, "bad-key", CREATE).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/admin/users").header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON).content(CREATE))
                .andExpect(status().isBadRequest());
    }

    @Test
    void disablingRevokesEverySessionAndEnablingDoesNotResurrectThemOrEraseCredit() throws Exception {
        String first = login("student");
        String second = login("student");
        jdbc.update("INSERT INTO zone (id, name, open_from, open_to) VALUES ('z_test', '测试区', '08:00', '22:00')");
        jdbc.update("INSERT INTO seat (id, zone_id, label) VALUES (91001, 'z_test', 'T-01')");
        jdbc.update("""
                INSERT INTO booking (user_id, seat_id, slot_start, slot_end, state, policy_version,
                    grace_period_minutes, check_in_deadline)
                VALUES ('student', 91001, '2099-01-01 10:00:00', '2099-01-01 11:00:00',
                    'PENDING_CHECKIN', 1, 15, '2099-01-01 10:15:00')
                """);
        jdbc.update("""
                INSERT INTO waiting_list_entry (zone_id, slot_start, slot_end, user_id)
                VALUES ('z_test', '2099-01-01 12:00:00', '2099-01-01 13:00:00', 'student')
                """);
        jdbc.update("""
                INSERT INTO credit_ledger (user_id, reason, rule_code, delta, idempotency_key)
                VALUES ('student', 'NO_SHOW', 'R_NO_SHOW', -5, 'user-management-credit')
                """);
        String key = key();
        change(admin, "student", false, key).andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM auth_session WHERE user_id = 'student'", Integer.class));
        for (String token : new String[] {first, second}) {
            mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                    .andExpect(status().isUnauthorized());
        }
        loginRequest("student").andExpect(status().isUnauthorized());
        change(admin, "student", false, key()).andExpect(status().isOk());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit WHERE action = 'SET_USER_ENABLED'", Integer.class));
        change(admin, "student", true, key()).andExpect(status().isOk());
        change(admin, "student", false, key).andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replay", "true"))
                .andExpect(jsonPath("$.enabled").value(false));
        assertEquals(1, jdbc.queryForObject("SELECT enabled FROM auth_user WHERE id = 'student'", Integer.class));
        change(admin, "student", true, key).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + first))
                .andExpect(status().isUnauthorized());
        String fresh = login("student");
        mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + fresh))
                .andExpect(status().isOk()).andExpect(jsonPath("$.user.credit_score").value(95));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM credit_ledger", Integer.class));
        assertEquals("PENDING_CHECKIN", jdbc.queryForObject("SELECT state FROM booking", String.class));
        assertEquals("WAITING", jdbc.queryForObject("SELECT status FROM waiting_list_entry", String.class));
    }

    @Test
    void protectsSelfAndLastAdminAndValidatesStatusRequest() throws Exception {
        change(admin, "admin", false, key()).andExpect(status().isBadRequest());
        change(admin, "missing", false, key()).andExpect(status().isNotFound());
        for (String body : new String[] {"{}", "null", "{\"enabled\":false,\"reason\":\" \"}"}) {
            mvc.perform(patch("/api/v1/admin/users/student").header("Authorization", "Bearer " + admin)
                            .header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        }
        addUser("admin2", "ADMIN");
        String admin2 = login("admin2");
        change(admin, "admin2", false, key()).andExpect(status().isOk());
        change(admin2, "admin", false, key()).andExpect(status().isUnauthorized());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM auth_user WHERE role = 'ADMIN' AND enabled = 1", Integer.class));
        change(admin, "student", false, key()).andExpect(status().isOk());
        jdbc.update("UPDATE auth_user SET locked_until = TIMESTAMP '2099-01-01 00:00:00' WHERE id = 'student'");
        change(admin, "student", true, key()).andExpect(status().isOk());
        loginRequest("student").andExpect(status().isLocked());
    }

    @Test
    void concurrentAdministratorDisablesCannotRemoveBothAdmins() throws Exception {
        addUser("admin2", "ADMIN");
        String admin2 = login("admin2");
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var one = executor.submit(() -> {
                start.await();
                return change(admin, "admin2", false, key()).andReturn().getResponse().getStatus();
            });
            var two = executor.submit(() -> {
                start.await();
                return change(admin2, "admin", false, key()).andReturn().getResponse().getStatus();
            });
            start.countDown();
            var statuses = java.util.List.of(one.get(15, java.util.concurrent.TimeUnit.SECONDS),
                    two.get(15, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(1, statuses.stream().filter(code -> code == 200).count());
            assertTrue(statuses.stream().allMatch(code -> code == 200 || code == 401 || code == 403));
        }
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM auth_user WHERE role = 'ADMIN' AND enabled = 1", Integer.class));
    }

    private void addUser(String name, String role) {
        jdbc.update("INSERT INTO auth_user (id, username, display_name, role, password_hash) VALUES (?, ?, ?, ?, ?)",
                name, name, name, role, PasswordHasher.hash(PASSWORD));
    }

    private String login(String username) throws Exception {
        return JsonPath.read(loginRequest(username).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.access_token");
    }

    private ResultActions loginRequest(String username) throws Exception {
        return mvc.perform(post("/api/v1/auth/login")
                .with(request -> {
                    request.setRemoteAddr("10.1.0." + (1 + Math.abs(username.hashCode() % 200)));
                    return request;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + username + "\",\"password\":\"" + PASSWORD + "\"}"));
    }

    private ResultActions create(String token, String key, String body) throws Exception {
        return mvc.perform(post("/api/v1/admin/users").header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions change(String token, String id, boolean enabled, String key) throws Exception {
        return mvc.perform(patch("/api/v1/admin/users/" + id).header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\":" + enabled + ",\"reason\":\"账号维护\"}"));
    }

    private static String key() {
        return UUID.randomUUID().toString().substring(0, 14) + "7" + UUID.randomUUID().toString().substring(15);
    }
}
