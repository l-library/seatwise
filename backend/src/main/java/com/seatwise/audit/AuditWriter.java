package com.seatwise.audit;

import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** 审计日志只追加（SRS 7.5.5）：写操作与模型变更都要留操作者、动作、对象与理由。 */
@Component
public class AuditWriter {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public AuditWriter(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    public void record(String actor, String action, String targetType, String targetId,
            String reason, Map<String, Object> payload) {
        String json = payload == null ? null : objectMapper.writeValueAsString(payload);
        jdbc.update("""
                INSERT INTO audit (actor, action, target_type, target_id, reason, payload)
                VALUES (?, ?, ?, ?, ?, ?)
                """, actor, action, targetType, targetId, reason, json);
    }
}
