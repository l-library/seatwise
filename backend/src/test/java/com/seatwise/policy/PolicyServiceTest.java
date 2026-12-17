package com.seatwise.policy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.seatwise.audit.AuditWriter;
import com.seatwise.common.Auth;
import com.seatwise.common.IdempotencyService;
import com.seatwise.credit.AppealRepository;
import com.seatwise.credit.CreditLedgerRepository;
import com.seatwise.credit.CreditRule;
import com.seatwise.credit.CreditRuleService;
import com.seatwise.credit.CreditService;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class PolicyServiceTest {

    private static final String KEY = "0190a5e2-0b7e-7c3a-9f10-3f9b0c6d2a11";

    private final PolicyRepository repository = mock(PolicyRepository.class);
    private final IdempotencyService idempotency = mock(IdempotencyService.class);
    private static final Map<String, Integer> DEFAULT_DELTAS = Map.of(
            "R_NO_SHOW", -5, "R_AWAY_TIMEOUT", -2, "R_CHECK_OUT", 1,
            "R_SESSION_END", 0, "R_USER_CANCEL", 0);

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final CreditRuleService creditRuleService = new CreditRuleService();
    private final PolicyService service = new PolicyService(
            repository, idempotency, mock(AuditWriter.class), objectMapper, creditRuleService);
    private final CreditService creditService = new CreditService(
            mock(CreditLedgerRepository.class), mock(AppealRepository.class), service, creditRuleService);

    @Test
    void missingRuleDeltasExposeAllDefaults() {
        when(repository.findActive()).thenReturn(Optional.of(policyRow(3, null)));

        assertStudentCurrentPolicy(3, DEFAULT_DELTAS);
    }

    @Test
    void emptyRuleDeltasExposeAllDefaults() {
        when(repository.findActive()).thenReturn(Optional.of(policyRow(3, Map.of())));

        assertStudentCurrentPolicy(3, DEFAULT_DELTAS);
    }

    @Test
    void partialRuleDeltasExposeCompleteEffectiveValues() {
        when(repository.findActive()).thenReturn(Optional.of(
                policyRow(3, Map.of("R_NO_SHOW", -7, "R_CHECK_OUT", 2))));

        assertStudentCurrentPolicy(3, Map.of(
                "R_NO_SHOW", -7, "R_AWAY_TIMEOUT", -2, "R_CHECK_OUT", 2,
                "R_SESSION_END", 0, "R_USER_CANCEL", 0));
    }

    @Test
    void zeroAndPositiveRuleDeltasArePreserved() {
        when(repository.findActive()).thenReturn(Optional.of(
                policyRow(3, Map.of("R_NO_SHOW", 0, "R_AWAY_TIMEOUT", 3))));

        assertStudentCurrentPolicy(3, Map.of(
                "R_NO_SHOW", 0, "R_AWAY_TIMEOUT", 3, "R_CHECK_OUT", 1,
                "R_SESSION_END", 0, "R_USER_CANCEL", 0));
    }

    @Test
    void policySwitchUsesEachResponseVersionWithoutRereadingActivePolicy() {
        Optional<PolicyRepository.Row> first = Optional.of(policyRow(3, null));
        Optional<PolicyRepository.Row> second = Optional.of(policyRow(4, Map.of("R_NO_SHOW", -8)));
        when(repository.findActive()).thenReturn(first, first, second, second);

        assertStudentCurrentPolicy(3, DEFAULT_DELTAS);
        verify(repository, times(2)).findActive();
        assertStudentCurrentPolicy(4, Map.of(
                "R_NO_SHOW", -8, "R_AWAY_TIMEOUT", -2, "R_CHECK_OUT", 1,
                "R_SESSION_END", 0, "R_USER_CANCEL", 0));
        verify(repository, times(4)).findActive();
    }

    @Test
    void activePolicyViewExposesDefaultAwayTimeout() {
        when(repository.findActive()).thenReturn(Optional.of(policyRow(3, null)));

        Map<String, Object> active = service.current(
                new Auth.CurrentUser("admin", Auth.Role.ADMIN));

        Map<?, ?> params = assertInstanceOf(Map.class, active.get("params"));
        assertEquals(30, params.get("away_timeout_minutes"));
        assertEquals(10, params.get("grace_period_minutes"));
    }

    @Test
    void retiredPolicyViewKeepsMissingAwayTimeout() {
        when(repository.findByVersion(2))
                .thenReturn(Optional.of(policyRow(2, "RETIRED", null)));

        Map<String, Object> historical = service.get(
                2, new Auth.CurrentUser("admin", Auth.Role.ADMIN));

        Map<?, ?> params = assertInstanceOf(Map.class, historical.get("params"));
        assertFalse(params.containsKey("away_timeout_minutes"));
    }

    private void assertStudentCurrentPolicy(int version, Map<String, Integer> expectedDeltas) {
        Map<String, Object> body = service.current(new Auth.CurrentUser("student", Auth.Role.STUDENT));

        assertEquals(version, body.get("policy_version"));
        assertEquals(Map.of(
                "grace_period_minutes", 10,
                "max_booking_minutes", Map.of("single", 120, "daily", 360),
                "credit_threshold", 75,
                "credit_rule_deltas", expectedDeltas), body.get("public_params"));
        assertFalse(body.containsKey("params"));

        Map<String, Integer> creditDeltas = new LinkedHashMap<>();
        List<?> rules = assertInstanceOf(List.class, creditService.rules().get("items"));
        rules.forEach(value -> {
            CreditRule rule = assertInstanceOf(CreditRule.class, value);
            creditDeltas.put(rule.code(), rule.delta());
        });
        assertEquals(expectedDeltas, creditDeltas);
    }

    private PolicyRepository.Row policyRow(int version, Map<String, Integer> deltas) {
        return policyRow(version, "ACTIVE", deltas);
    }

    private PolicyRepository.Row policyRow(int version, String status,
            Map<String, Integer> deltas) {
        Map<String, Object> params = new LinkedHashMap<>(Map.of(
                "grace_period_minutes", 10,
                "max_booking_minutes", Map.of("single", 120, "daily", 360),
                "credit_threshold", 75,
                "oversell_ratio_max", 0.05));
        if (deltas != null) {
            params.put("credit_rule_deltas", deltas);
        }
        LocalDateTime at = LocalDateTime.parse("2026-12-11T00:00:00");
        return new PolicyRepository.Row(version, objectMapper.writeValueAsString(params),
                status, at, "admin", "调整政策", at);
    }

    @Test
    void newKeyReactivatesRetiredVersionForRollback() {
        when(repository.findByVersion(2))
                .thenReturn(Optional.of(row(2, "RETIRED")))
                .thenReturn(Optional.of(row(2, "ACTIVE")));
        when(repository.activate(2)).thenReturn(1);
        when(idempotency.claimClientKey(KEY, "admin", "ACTIVATE", "2", "回滚到 2", "true"))
                .thenReturn(Optional.empty());

        PolicyService.Activation activation = service.activate(2, true, "回滚到 2", "admin", KEY);

        verify(repository).supersedeActive();
        verify(repository).activate(2);
        assertFalse(activation.replay());
        assertEquals("ACTIVE", activation.body().get("status"));
    }

    @Test
    void repeatedKeyReplaysWithoutMovingPointer() {
        when(idempotency.claimClientKey(KEY, "admin", "ACTIVATE", "2", "回滚到 2", "true"))
                .thenReturn(Optional.of(
                        new IdempotencyService.Replay(
                        "ACTIVATE", KEY, "2", "policy:2", 200,
                        "{\"policy_version\":2,\"status\":\"ACTIVE\"}", false)));

        PolicyService.Activation activation = service.activate(2, true, "回滚到 2", "admin", KEY);

        verify(repository, never()).supersedeActive();
        verify(repository, never()).activate(anyInt());
        assertTrue(activation.replay());
    }

    private static PolicyRepository.Row row(int version, String status) {
        LocalDateTime at = LocalDateTime.parse("2026-02-01T00:00:00");
        return new PolicyRepository.Row(version, "{}", status, at, "admin", "回滚", at);
    }
}
