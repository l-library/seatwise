package com.seatwise.policy;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/** Reads the append-only simulation_report table (UC-14). */
@Repository
public class SimulationRepository {

    public record Row(String simulationId, int baselinePolicyVersion, String candidateParams,
            LocalDate windowFrom, LocalDate windowTo, String status, boolean directionOnly,
            String results, String dataNotes, BigDecimal coverage, String modelVersion,
            String createdBy, LocalDateTime createdAt) {
    }

    private static final RowMapper<Row> MAPPER = (rs, index) -> new Row(
            rs.getString("simulation_id"),
            rs.getInt("baseline_policy_version"),
            rs.getString("candidate_params"),
            rs.getDate("window_from").toLocalDate(),
            rs.getDate("window_to").toLocalDate(),
            rs.getString("status"),
            rs.getBoolean("direction_only"),
            rs.getString("results"),
            rs.getString("data_notes"),
            rs.getBigDecimal("coverage"),
            rs.getString("model_version"),
            rs.getString("created_by"),
            rs.getTimestamp("created_at").toLocalDateTime());

    private final JdbcTemplate jdbc;

    public SimulationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Row> find(String simulationId) {
        List<Row> rows = jdbc.query("""
                SELECT simulation_id, baseline_policy_version, candidate_params,
                       window_from, window_to, status, direction_only, results,
                       data_notes, coverage, model_version, created_by, created_at
                FROM simulation_report
                WHERE simulation_id = ?
                """, MAPPER, simulationId);
        return rows.stream().findFirst();
    }

    public List<Row> findDoneByPolicyVersion(int baselinePolicyVersion) {
        return jdbc.query("""
                SELECT simulation_id, baseline_policy_version, candidate_params,
                       window_from, window_to, status, direction_only, results,
                       data_notes, coverage, model_version, created_by, created_at
                FROM simulation_report
                WHERE baseline_policy_version = ? AND status = 'DONE'
                ORDER BY created_at DESC, id DESC
                """, MAPPER, baselinePolicyVersion);
    }
}
