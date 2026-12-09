package com.seatwise.policy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.seatwise.audit.AuditWriter;
import java.time.LocalDateTime;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class PolicyServiceTest {

    private static final String KEY = "0190a5e2-0b7e-7c3a-9f10-3f9b0c6d2a11";

    private final PolicyRepository repository = mock(PolicyRepository.class);
    private final PolicyIdempotencyRepository idempotency = mock(PolicyIdempotencyRepository.class);
    private final PolicyService service = new PolicyService(
            repository, idempotency, mock(AuditWriter.class), mock(ObjectMapper.class));

    @Test
    void newKeyReactivatesRetiredVersionForRollback() {
        when(repository.findByVersion(2))
                .thenReturn(Optional.of(row(2, "RETIRED")))
                .thenReturn(Optional.of(row(2, "ACTIVE")));
        when(repository.activate(2)).thenReturn(1);
        when(idempotency.claim(KEY, "ACTIVATE", "2")).thenReturn(true);

        PolicyService.Activation activation = service.activate(2, true, "回滚到 2", "admin", KEY);

        verify(repository).supersedeActive();
        verify(repository).activate(2);
        assertFalse(activation.replay());
        assertEquals("ACTIVE", activation.body().get("status"));
    }

    @Test
    void repeatedKeyReplaysWithoutMovingPointer() {
        when(repository.findByVersion(2)).thenReturn(Optional.of(row(2, "ACTIVE")));
        when(idempotency.claim(KEY, "ACTIVATE", "2")).thenReturn(false);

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
