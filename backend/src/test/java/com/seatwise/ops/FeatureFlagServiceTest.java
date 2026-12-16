package com.seatwise.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.seatwise.audit.AuditWriter;
import com.seatwise.common.ProblemException;
import com.seatwise.policy.PolicyRepository;
import com.seatwise.prediction.ModelRepository;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class FeatureFlagServiceTest {

    @Test
    void updateMergesFlagsAndChecksVersion() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:flags-" + UUID.randomUUID()
                        + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "sa", "sa"));
        jdbc.execute("""
                CREATE TABLE feature_flag (
                    id TINYINT PRIMARY KEY, prediction BOOLEAN NOT NULL,
                    waitlist BOOLEAN NOT NULL, oversell BOOLEAN NOT NULL, llm BOOLEAN NOT NULL,
                    version BIGINT NOT NULL, reason VARCHAR(500) NOT NULL,
                    updated_by VARCHAR(64) NOT NULL,
                    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP)
                """);
        jdbc.update("""
                INSERT INTO feature_flag VALUES
                    (1, TRUE, TRUE, FALSE, FALSE, 1, 'initial', 'system', CURRENT_TIMESTAMP)
                """);
        PolicyRepository policies = mock(PolicyRepository.class);
        when(policies.findActive()).thenReturn(Optional.of(new PolicyRepository.Row(
                2, "{}", "ACTIVE", LocalDateTime.now(), "system", "demo", LocalDateTime.now())));
        ModelRepository models = mock(ModelRepository.class);
        when(models.active("FIND_SEAT")).thenReturn(Optional.of(new ModelRepository.Row(
                "d2-test", "FIND_SEAT", "ACTIVE", null, null, "{}", "{}", "d2.onnx")));
        AuditWriter audit = mock(AuditWriter.class);
        FeatureFlagService service = new FeatureFlagService(jdbc, policies, models, audit);

        FeatureFlagService.Snapshot updated = service.update(
                java.util.Map.of("prediction", false), "预测演练", "operator-1", 1L);

        assertFalse(updated.prediction());
        assertTrue(updated.waitlist());
        assertEquals(2L, updated.version());
        assertFalse(service.snapshot().prediction());
        assertEquals(2, jdbc.queryForObject(
                "SELECT version FROM feature_flag WHERE id = 1", Integer.class));
        ProblemException conflict = assertThrows(ProblemException.class, () ->
                service.update(java.util.Map.of("prediction", true), "stale", "operator-1", 1L));
        assertEquals(409, conflict.status().value());
    }

    @Test
    void rejectsFlagsThisScopeCannotEnable() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:flags-reject-" + UUID.randomUUID()
                        + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "sa", "sa"));
        jdbc.execute("""
                CREATE TABLE feature_flag (
                    id TINYINT PRIMARY KEY, prediction BOOLEAN NOT NULL,
                    waitlist BOOLEAN NOT NULL, oversell BOOLEAN NOT NULL, llm BOOLEAN NOT NULL,
                    version BIGINT NOT NULL, reason VARCHAR(500) NOT NULL,
                    updated_by VARCHAR(64) NOT NULL,
                    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP)
                """);
        jdbc.update("""
                INSERT INTO feature_flag VALUES
                    (1, TRUE, TRUE, FALSE, FALSE, 1, 'initial', 'system', CURRENT_TIMESTAMP)
                """);
        FeatureFlagService service = new FeatureFlagService(jdbc,
                mock(PolicyRepository.class), mock(ModelRepository.class), mock(AuditWriter.class));

        assertThrows(ProblemException.class, () ->
                service.update(java.util.Map.of("llm", true), "try", "operator-1", null));
        assertThrows(ProblemException.class, () ->
                service.update(java.util.Map.of("oversell", true), "try", "operator-1", null));
        assertEquals(1, jdbc.queryForObject(
                "SELECT version FROM feature_flag WHERE id = 1", Integer.class));
    }
}
