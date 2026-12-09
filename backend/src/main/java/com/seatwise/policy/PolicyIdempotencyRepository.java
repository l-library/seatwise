package com.seatwise.policy;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 政策生效的幂等落点：唯一键 (business_key, op, version)（API.md 1.6、SRS 7.3.1）。 */
@Repository
public class PolicyIdempotencyRepository {

    private final JdbcTemplate jdbc;

    public PolicyIdempotencyRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** @return true 表示首次请求，false 表示命中已存在的幂等键（重放）。 */
    public boolean claim(String businessKey, String op, String version) {
        try {
            jdbc.update("""
                    INSERT INTO idempotency (business_key, op, version, result_ref)
                    VALUES (?, ?, ?, ?)
                    """, businessKey, op, version, "policy:" + businessKey);
            return true;
        } catch (DuplicateKeyException ex) {
            return false;
        }
    }
}
