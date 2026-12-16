package com.seatwise.policy;

import com.seatwise.prediction.PredictionProperties;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Component;

/** Writes simulation tasks through the prediction/result-table account. */
@Component
public class SimulationReportWriter {

    private final JdbcTemplate writer;

    public SimulationReportWriter(PredictionProperties properties) {
        if (properties.getReadonlyPassword().isBlank()) {
            writer = null;
            return;
        }
        DriverManagerDataSource source = new DriverManagerDataSource();
        source.setUrl(properties.getReadonlyUrl());
        source.setUsername(properties.getReadonlyUsername());
        source.setPassword(properties.getReadonlyPassword());
        writer = new JdbcTemplate(source);
    }

    public void insertFailed(String simulationId, int baselinePolicyVersion,
            String candidateParams, LocalDate windowFrom, LocalDate windowTo,
            String dataNotes, String operator) {
        if (writer == null) {
            throw new IllegalStateException("simulation writer account is not configured");
        }
        writer.update("""
                INSERT INTO simulation_report
                    (simulation_id, baseline_policy_version, candidate_params, window_from,
                     window_to, status, direction_only, results, data_notes, created_by)
                VALUES (?, ?, ?, ?, ?, 'FAILED', 0, '[]', ?, ?)
                """, simulationId, baselinePolicyVersion, candidateParams,
                java.sql.Date.valueOf(windowFrom), java.sql.Date.valueOf(windowTo),
                dataNotes, operator);
    }

    public void insertDone(String simulationId, int baselinePolicyVersion,
            String candidateParams, LocalDate windowFrom, LocalDate windowTo,
            boolean directionOnly, String results, String dataNotes, double coverage,
            String modelVersion, String operator) {
        if (writer == null) {
            throw new IllegalStateException("simulation writer account is not configured");
        }
        writer.update("""
                INSERT INTO simulation_report
                    (simulation_id, baseline_policy_version, candidate_params, window_from,
                     window_to, status, direction_only, results, data_notes, coverage,
                     model_version, created_by)
                VALUES (?, ?, ?, ?, ?, 'DONE', ?, ?, ?, ?, ?, ?)
                """, simulationId, baselinePolicyVersion, candidateParams,
                java.sql.Date.valueOf(windowFrom), java.sql.Date.valueOf(windowTo),
                directionOnly, results, dataNotes, BigDecimal.valueOf(coverage),
                modelVersion, operator);
    }
}
