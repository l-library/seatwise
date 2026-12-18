package com.seatwise.prediction;

import java.sql.Date;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Reads the B3 daily demand history used by long-horizon forecasts. */
@Repository
public class LongHorizonHistoryRepository {

    private final JdbcTemplate jdbc;

    public LongHorizonHistoryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<LocalDate> latestDemandDay() {
        return jdbc.query("SELECT MAX(demand_date) FROM daily_demand_history", rs -> {
            if (!rs.next() || rs.getDate(1) == null) {
                return Optional.empty();
            }
            return Optional.of(rs.getDate(1).toLocalDate());
        });
    }

    public Map<LocalDate, Double> demandBetween(LocalDate from, LocalDate toExclusive) {
        Map<LocalDate, Double> values = new LinkedHashMap<>();
        jdbc.query("""
                SELECT demand_date, demand
                FROM daily_demand_history
                WHERE demand_date >= ? AND demand_date < ?
                ORDER BY demand_date
                """, rs -> {
                    values.put(rs.getDate("demand_date").toLocalDate(), rs.getDouble("demand"));
                }, Date.valueOf(from), Date.valueOf(toExclusive));
        return values;
    }

}
