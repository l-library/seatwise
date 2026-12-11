package com.seatwise.common;

import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Shared application boundary for client and business idempotency records. */
@Service
public class IdempotencyService {

    public record Replay(String operation, String resultRef) {
    }

    private final JdbcTemplate jdbc;

    public IdempotencyService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Replay> findClientKey(String clientKey) {
        List<Replay> rows = jdbc.query(
                "SELECT op, result_ref FROM idempotency WHERE client_key = ?",
                (rs, rowNumber) -> new Replay(rs.getString("op"), rs.getString("result_ref")),
                clientKey);
        return rows.stream().findFirst();
    }

    public Optional<String> findBusinessResult(String businessKey, String operation, String version) {
        return findBusinessResult(businessKey, operation, version, false);
    }

    public Optional<String> findBusinessResultForUpdate(
            String businessKey,
            String operation,
            String version) {
        return findBusinessResult(businessKey, operation, version, true);
    }

    public void recordClientKey(
            String clientKey,
            String businessKey,
            String operation,
            String version,
            String resultRef) {
        jdbc.update("""
                INSERT INTO idempotency (client_key, business_key, op, version, result_ref)
                VALUES (?, ?, ?, ?, ?)
                """, clientKey, businessKey, operation, version, resultRef);
    }

    public void recordBusinessResult(
            String businessKey,
            String operation,
            String version,
            String resultRef) {
        jdbc.update("""
                INSERT INTO idempotency (business_key, op, version, result_ref)
                VALUES (?, ?, ?, ?)
                """, businessKey, operation, version, resultRef);
    }

    private Optional<String> findBusinessResult(
            String businessKey,
            String operation,
            String version,
            boolean forUpdate) {
        String sql = """
                SELECT result_ref FROM idempotency
                WHERE business_key = ? AND op = ? AND version = ?
                """ + (forUpdate ? " FOR UPDATE" : "");
        List<String> rows = jdbc.query(
                sql,
                (rs, rowNumber) -> rs.getString("result_ref"),
                businessKey,
                operation,
                version);
        return rows.stream().findFirst();
    }
}
