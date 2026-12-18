package com.seatwise.insight;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class SummaryAggregationServiceTest {

    @Test
    void countsActualPresenceAcrossMidnightExcludingAwayAndReleasedTime() {
        JdbcTemplate jdbc = database();
        jdbc.update("INSERT INTO zone (id,name,open_from,open_to) VALUES ('z','安静区','00:00','23:59')");
        jdbc.update("INSERT INTO seat (id,zone_id,label) VALUES (1,'z','A-01'),(2,'z','A-02')");
        jdbc.update("""
                INSERT INTO booking (id,user_id,seat_id,slot_start,slot_end,state,settle_reason,
                    policy_version,grace_period_minutes,check_in_deadline)
                VALUES (1,'reader',1,'2025-01-01 23:30:00','2025-01-02 01:00:00','FINISHED',
                    'CHECK_OUT',1,30,'2025-01-02 00:00:00'),
                    (2,'absent',2,'2025-01-01 23:30:00','2025-01-02 01:00:00','NO_SHOW',
                    'NO_SHOW',1,30,'2025-01-02 00:00:00')
                """);
        for (String[] event : List.of(
                new String[]{"STATE_IN_USE", "2025-01-01 23:35:00"},
                new String[]{"STATE_AWAY", "2025-01-01 23:50:00"},
                new String[]{"STATE_IN_USE", "2025-01-02 00:10:00"},
                new String[]{"STATE_FINISHED", "2025-01-02 00:40:00"})) {
            jdbc.update("INSERT INTO booking_event (booking_id,event,actor,at) VALUES (1,?,'reader',?)",
                    event[0], event[1]);
        }
        SummaryAggregationService service = new SummaryAggregationService(jdbc);
        LocalDate from = LocalDate.of(2025, 1, 1);
        int count = service.aggregate(from, from.plusDays(2));
        assertEquals(3, count);
        assertEquals(45L, jdbc.queryForObject("SELECT SUM(used_minutes) FROM zone_slot_metrics", Long.class));
        assertEquals(30L, jdbc.queryForObject("SELECT SUM(waste_minutes) FROM zone_slot_metrics", Long.class));
        var rows = new InsightRepository(jdbc).summary(from, from.plusDays(2), null);
        assertEquals(15L, rows.get(0).usedMinutes());
        assertEquals(30L, rows.get(1).usedMinutes());
        assertEquals(1L, rows.stream().mapToLong(InsightRepository.SummaryRow::violationCount).sum());
        assertEquals(count, service.aggregate(from, from.plusDays(2)));
        assertEquals(45L, jdbc.queryForObject("SELECT SUM(used_minutes) FROM zone_slot_metrics", Long.class));
    }

    private static JdbcTemplate database() {
        var source = new SingleConnectionDataSource("jdbc:h2:mem:insight-" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "sa", true);
        new ResourceDatabasePopulator(new ClassPathResource("schema-test.sql")).execute(source);
        return new JdbcTemplate(source);
    }
}
