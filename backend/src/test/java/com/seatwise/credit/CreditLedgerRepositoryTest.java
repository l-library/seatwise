package com.seatwise.credit;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class CreditLedgerRepositoryTest {

    @Test
    void accountAndLedgerClampScoresWithoutChangingDeltas() {
        JdbcTemplate jdbc = database();
        CreditLedgerRepository ledger = new CreditLedgerRepository(jdbc);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1);
        add(jdbc, "reward", 1, now);
        assertEquals(100, ledger.score("reward", 180));
        assertEquals(100, ledger.page("reward", 20, 0).getFirst().scoreAfter());
        assertEquals(1, ledger.page("reward", 20, 0).getFirst().delta());
        add(jdbc, "reward", -5, now);
        assertEquals(96, ledger.score("reward", 180));
        assertEquals(96, ledger.page("reward", 20, 0).getFirst().scoreAfter());
        add(jdbc, "penalty", -200, now);
        assertEquals(0, ledger.score("penalty", 180));
        assertEquals(0, ledger.page("penalty", 20, 0).getFirst().scoreAfter());
    }

    @Test
    void historicalScoresUseTheirOwnRollingWindowAndOrderedTies() {
        JdbcTemplate jdbc = database();
        CreditLedgerRepository ledger = new CreditLedgerRepository(jdbc);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1);
        add(jdbc, "reader", -20, now.minusDays(181));
        add(jdbc, "reader", -5, now);
        add(jdbc, "reader", 5, now);
        assertEquals(100, ledger.score("reader", 180));
        var page = ledger.page("reader", 2, 0);
        assertEquals(100, page.get(0).scoreAfter());
        assertEquals(95, page.get(1).scoreAfter());
        assertEquals(80, ledger.page("reader", 1, 2).getFirst().scoreAfter());
    }

    private static void add(JdbcTemplate jdbc, String user, int delta, LocalDateTime at) {
        jdbc.update("""
                INSERT INTO credit_ledger (user_id, reason, rule_code, delta, idempotency_key, at)
                VALUES (?, 'CHECK_OUT', 'R_CHECK_OUT', ?, ?, ?)
                """, user, delta, UUID.randomUUID().toString(), at);
    }

    private static JdbcTemplate database() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:credit-" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "sa");
        new ResourceDatabasePopulator(new ClassPathResource("schema-test.sql")).execute(source);
        return new JdbcTemplate(source);
    }
}
