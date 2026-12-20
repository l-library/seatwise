package com.seatwise.insight;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.seatwise.prediction.PredictionProperties;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class ForecastHistoryServiceTest {

    private static final LocalDate ANCHOR = LocalDate.of(2026, 12, 19);
    private JdbcTemplate jdbc;
    private ForecastHistoryService service;

    @BeforeEach
    void setUp() {
        String url = "jdbc:h2:mem:forecast-history-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        var source = new SingleConnectionDataSource(url, "sa", "sa", true);
        new ResourceDatabasePopulator(new ClassPathResource("schema-test.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        var properties = new PredictionProperties();
        properties.setReadonlyUrl(url);
        properties.setReadonlyUsername("sa");
        properties.setReadonlyPassword("sa");
        // Shanghai has reached Dec 20 while UTC is still Dec 19.
        service = new ForecastHistoryService(properties,
                Clock.fixed(Instant.parse("2026-12-19T16:05:00Z"), ZoneOffset.UTC));
        jdbc.update("INSERT INTO zone (id,name,open_from,open_to) VALUES ('z','安静区','00:00','23:59')");
        for (int user = 1; user <= 5; user++) {
            jdbc.update("INSERT INTO seat (id,zone_id,label) VALUES (?,'z',?)", user, "A-" + user);
        }
        for (int day = 0; day < 29; day++) {
            LocalDateTime start = ANCHOR.minusDays(28L - day).atStartOfDay().minusHours(8);
            for (int user = 1; user <= 5; user++) {
                long id = day * 5L + user;
                jdbc.update("""
                        INSERT INTO booking (id,user_id,seat_id,slot_start,slot_end,state,
                            policy_version,grace_period_minutes,check_in_deadline,created_at)
                        VALUES (?,?,?,?,?,'FINISHED',1,15,?,?)
                        """, id, "reader-" + user, user, Timestamp.valueOf(start),
                        Timestamp.valueOf(start.plusDays(1)), Timestamp.valueOf(start.plusMinutes(15)),
                        Timestamp.valueOf(start.minusHours(1)));
                event(id, "STATE_IN_USE", start);
                event(id, "STATE_FINISHED", start.plusDays(1).minusMinutes(1));
            }
        }
    }

    @Test
    void usesShanghaiCompleteDaysAndRollsTheSame28DayWindow() {
        var snapshot = service.snapshot("z", null).orElseThrow();
        assertEquals(ANCHOR, snapshot.anchor());
        assertEquals(28, snapshot.demand().size());
        assertTrue(snapshot.demand().stream().allMatch(value -> value == 5.0));
        assertEquals(672, snapshot.hours().size());
        assertEquals(1.0, snapshot.coverage());
        assertEquals(ANCHOR.minusDays(27).atStartOfDay(), snapshot.hours().getFirst().slotStart());
        assertEquals(ANCHOR.minusDays(1), service.snapshot("z", ANCHOR).orElseThrow().anchor());
        assertTrue(service.snapshot("z", ANCHOR.plusDays(2)).isEmpty());
    }

    @Test
    void overnightPresenceUsesTheLastObservedDayNotTheBookingStartDay() {
        jdbc.update("DELETE FROM booking_event WHERE booking_id BETWEEN 141 AND 145");
        LocalDateTime start = ANCHOR.minusDays(1).atTime(23, 0).minusHours(8);
        jdbc.update("UPDATE booking SET slot_start = ?, slot_end = ? WHERE id BETWEEN 141 AND 145",
                Timestamp.valueOf(start), Timestamp.valueOf(start.plusHours(2)));
        for (long id = 141; id <= 145; id++) {
            event(id, "STATE_IN_USE", start);
            event(id, "STATE_FINISHED", start.plusHours(2));
        }
        var snapshot = service.snapshot("z", null).orElseThrow();
        assertEquals(ANCHOR, snapshot.anchor());
        assertEquals(ANCHOR.atStartOfDay(), snapshot.hours().getLast().slotStart());
        assertEquals(5.0, snapshot.hours().getLast().occupied());
    }

    @Test
    void ongoingOvernightBookingDoesNotMakeTodayACompleteDay() {
        jdbc.update("DELETE FROM booking_event WHERE booking_id BETWEEN 141 AND 145");
        LocalDateTime start = ANCHOR.atTime(23, 0).minusHours(8);
        jdbc.update("UPDATE booking SET slot_start = ?, slot_end = ? WHERE id BETWEEN 141 AND 145",
                Timestamp.valueOf(start), Timestamp.valueOf(start.plusHours(2)));
        for (long id = 141; id <= 145; id++) {
            event(id, "STATE_IN_USE", start);
        }
        var snapshot = service.snapshot("z", null).orElseThrow();
        assertEquals(ANCHOR, snapshot.anchor());
        assertEquals(ANCHOR.atTime(23, 0), snapshot.hours().getLast().slotStart());
        assertEquals(5.0, snapshot.hours().getLast().occupied());
    }

    @Test
    void excludesAwayTimeAndCountsReturnAsPresenceNotAnotherDailyArrival() {
        long id = 141;
        LocalDateTime start = ANCHOR.atStartOfDay().minusHours(8);
        event(id, "STATE_AWAY", start.plusMinutes(10));
        event(id, "STATE_IN_USE", start.plusMinutes(20));
        event(id, "STATE_FINISHED", start.plusMinutes(30));
        var snapshot = service.snapshot("z", null).orElseThrow();
        assertEquals(5.0, snapshot.demand().getLast());
        var hour = snapshot.hours().stream()
                .filter(value -> value.slotStart().equals(ANCHOR.atStartOfDay())).findFirst().orElseThrow();
        assertEquals(4.0 + 20.0 / 60.0, hour.occupied(), 0.000001);
    }

    @Test
    void distinguishesAnObservedZeroFromAMissingDay() {
        jdbc.update("DELETE FROM booking_event WHERE booking_id BETWEEN 6 AND 10");
        LocalDateTime start = ANCHOR.minusDays(27).atStartOfDay().minusHours(8);
        for (long id = 6; id <= 10; id++) {
            event(id, "STATE_NO_SHOW", start.plusMinutes(15));
        }
        var snapshot = service.snapshot("z", null).orElseThrow();
        assertEquals(0.0, snapshot.demand().getFirst());
        assertEquals(0.0, snapshot.hours().getFirst().occupied());
        jdbc.update("DELETE FROM booking_event WHERE booking_id BETWEEN 6 AND 10");
        assertTrue(service.snapshot("z", null).isEmpty());
    }

    @Test
    void suppressesSmallHourGroupsInsteadOfTreatingThemAsZero() {
        jdbc.update("UPDATE booking SET slot_start = DATEADD('HOUR', 1, slot_start) WHERE seat_id = 5");
        var snapshot = service.snapshot("z", null).orElseThrow();
        assertEquals(28 * 23, snapshot.hours().size());
        assertTrue(snapshot.hours().stream().noneMatch(hour -> hour.slotStart().getHour() == 0));
        assertEquals(23.0 / 24.0, snapshot.coverage());
    }

    @Test
    void historicalSnapshotIgnoresFutureStateAndLateCreatedBookings() {
        var before = service.snapshot("z", ANCHOR.plusDays(1)).orElseThrow();
        jdbc.update("UPDATE booking SET state = 'CANCELLED'");
        event(141, "STATE_CANCELLED", ANCHOR.plusDays(1).atStartOfDay());
        assertEquals(before, service.snapshot("z", ANCHOR.plusDays(1)).orElseThrow());
        jdbc.update("UPDATE booking SET created_at = TIMESTAMP '2026-12-20 00:00:00' WHERE id BETWEEN 6 AND 10");
        assertTrue(service.snapshot("z", ANCHOR.plusDays(1)).isEmpty());
    }

    @Test
    void noReadonlyCredentialsMeansNoHistoryAccess() {
        var disabled = new ForecastHistoryService(new PredictionProperties());
        assertTrue(disabled.snapshot("z", null).isEmpty());
    }

    private void event(long booking, String state, LocalDateTime at) {
        jdbc.update("INSERT INTO booking_event (booking_id,event,actor,at) VALUES (?,?,'reader',?)",
                booking, state, Timestamp.valueOf(at));
    }
}
