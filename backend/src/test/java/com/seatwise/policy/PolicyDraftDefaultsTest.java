package com.seatwise.policy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.seatwise.common.ProblemException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * V6 基线没有 away_timeout_minutes：部分草稿必须得到统一默认 30，且不得回写生效版本；
 * 客户端显式提交非法值时仍由 PolicyValidator 拒绝。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:policy-draft-defaults;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"
})
@ActiveProfiles("test")
class PolicyDraftDefaultsTest {

    private static final String BASELINE_WITHOUT_AWAY_TIMEOUT = """
            {"grace_period_minutes":15,"max_booking_minutes":{"single":240,"daily":480},\
            "credit_threshold":60,"oversell_ratio_max":0.05,"waitlist_capacity_per_slot":20,\
            "waitlist_confirm_timeout_minutes":10,"credit_priority_tiers":\
            [{"min_score":95,"advance_booking_hours":72},{"min_score":85,"advance_booking_hours":48}],\
            "peak_rotation_interval_minutes":120,"credit_rule_deltas":{"R_NO_SHOW":-5,\
            "R_AWAY_TIMEOUT":-2,"R_CHECK_OUT":1,"R_SESSION_END":0,"R_USER_CANCEL":0}}""";

    @Autowired
    private PolicyService policyService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void resetPolicy() {
        jdbcTemplate.update("DELETE FROM policy_version WHERE version <> 1");
        jdbcTemplate.update(
                "UPDATE policy_version SET params = ? WHERE version = 1",
                BASELINE_WITHOUT_AWAY_TIMEOUT);
    }

    @Test
    void partialDraftOnLegacyBaselineGetsDefault30WithoutRewritingActivePolicy() {
        int version = (Integer) policyService.createDraft(
                Map.of("grace_period_minutes", 20),
                "调整宽限期",
                "operator").get("policy_version");

        String draftParams = params(version);
        assertTrue(draftParams.contains("\"away_timeout_minutes\":30"));
        assertTrue(draftParams.contains("\"grace_period_minutes\":20"));
        assertEquals(30, policyService.bookingPolicy(version).awayTimeoutMinutes());
        assertEquals(BASELINE_WITHOUT_AWAY_TIMEOUT, params(1));
    }

    @Test
    void explicitValidAwayTimeoutIsNotOverwrittenByDefault() {
        int version = (Integer) policyService.createDraft(
                Map.of("away_timeout_minutes", 45),
                "显式设置暂离超时",
                "operator").get("policy_version");

        assertTrue(params(version).contains("\"away_timeout_minutes\":45"));
    }

    @Test
    void explicitInvalidAwayTimeoutIsStillRejected() {
        assertRejected(null);
        assertRejected("30");
        assertRejected(4);
        assertRejected(61);
    }

    private void assertRejected(Object awayTimeoutMinutes) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("away_timeout_minutes", awayTimeoutMinutes);

        ProblemException exception = assertThrows(
                ProblemException.class,
                () -> policyService.createDraft(params, "非法参数", "operator"));

        assertEquals(HttpStatus.BAD_REQUEST, exception.status());
        assertEquals("POLICY_PARAM_OUT_OF_RANGE", exception.code());
    }

    private String params(int version) {
        return jdbcTemplate.queryForObject(
                "SELECT params FROM policy_version WHERE version = ?",
                String.class,
                version);
    }
}
