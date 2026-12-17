package com.seatwise.prediction;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/** 模型版本与按族生效指针（SRS 7.5.3 / UC-15）。 */
@Repository
public class ModelRepository {

    public record Row(String modelVersion, String family, String status, LocalDate trainedFrom,
            LocalDate trainedTo, String metrics, String gates, String artifactFile) {
    }

    private static final RowMapper<Row> MAPPER = (rs, index) -> new Row(
            rs.getString("model_version"),
            rs.getString("family"),
            rs.getString("status"),
            rs.getDate("trained_from").toLocalDate(),
            rs.getDate("trained_to").toLocalDate(),
            rs.getString("metrics"),
            rs.getString("gates"),
            rs.getString("artifact_file"));

    private final JdbcTemplate jdbc;

    public ModelRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Row> all() {
        return jdbc.query("""
                SELECT model_version, family, status, trained_from, trained_to,
                       metrics, gates, artifact_file
                FROM model_version
                ORDER BY family, model_version
                """, MAPPER);
    }

    public List<String> rollbackCandidates() {
        return jdbc.queryForList("""
                SELECT model_version FROM model_version
                WHERE status = 'ROLLED_BACK' AND last_active_at IS NOT NULL
                ORDER BY last_active_at DESC, model_version DESC
                """, String.class);
    }

    public Optional<Row> find(String modelVersion) {
        return jdbc.query("""
                SELECT model_version, family, status, trained_from, trained_to,
                       metrics, gates, artifact_file
                FROM model_version
                WHERE model_version = ?
                """, MAPPER, modelVersion).stream().findFirst();
    }

    public Optional<Row> active(String family) {
        return jdbc.query("""
                SELECT model_version, family, status, trained_from, trained_to,
                       metrics, gates, artifact_file
                FROM model_version
                WHERE family = ? AND status = 'ACTIVE'
                """, MAPPER, family).stream().findFirst();
    }

    public int deactivateActive(String family) {
        return jdbc.update("""
                UPDATE model_version
                SET status = 'ROLLED_BACK', last_active_at = CURRENT_TIMESTAMP,
                           updated_at = CURRENT_TIMESTAMP
                WHERE family = ? AND status = 'ACTIVE'
                """, family);
    }

    public int activate(String modelVersion) {
        return jdbc.update("""
                UPDATE model_version
                SET status = 'ACTIVE', last_active_at = CURRENT_TIMESTAMP,
                           updated_at = CURRENT_TIMESTAMP
                WHERE model_version = ?
                """, modelVersion);
    }
}
