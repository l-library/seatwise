package com.seatwise.facility;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.seatwise.booking.BookingEngineService;
import com.seatwise.common.ProblemException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
class SeatLayoutMysqlConcurrencyTest {

    @Container
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("seatwise").withUsername("seatwise_migrator").withPassword("seatwise_migrator")
            .withCopyFileToContainer(MountableFile.forClasspathResource("mysql-test-init.sql"),
                    "/docker-entrypoint-initdb.d/01-seatwise-test-users.sql");

    @Autowired
    private SeatLayoutService layouts;

    @Autowired
    private FacilityService facilities;

    @Autowired
    private BookingEngineService bookings;

    @Autowired
    private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "seatwise_app");
        registry.add("spring.datasource.password", () -> "seatwise_app");
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.sql.init.mode", () -> "never");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.url", MYSQL::getJdbcUrl);
        registry.add("spring.flyway.user", () -> "root");
        registry.add("spring.flyway.password", MYSQL::getPassword);
    }

    @BeforeEach
    void reset() {
        JdbcTemplate root = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()));
        for (String table : List.of("audit", "idempotency_lock", "idempotency", "booking_event",
                "credit_ledger", "waiting_list_entry", "booking", "zone_closure", "seat", "zone")) {
            root.update("DELETE FROM " + table);
        }
        jdbc.update("INSERT INTO zone (id, name, open_from, open_to, capacity) "
                + "VALUES ('layout', 'Layout', '08:00', '22:00', 1)");
        jdbc.update("INSERT INTO seat (zone_id, label, status) VALUES ('layout', 'A-01', 'ACTIVE')");
        jdbc.update("INSERT INTO seat (zone_id, label, status) VALUES ('layout', 'A-02', 'ACTIVE')");
    }

    @Test
    void twoEditorsCannotOverwriteEachOther() throws Exception {
        String body = body("layout", true);
        List<String> results = race(List.of(
                () -> save("layout", body, UUID.randomUUID().toString()),
                () -> save("layout", body, UUID.randomUUID().toString())));
        assertEquals(1, results.stream().filter("OK"::equals).count());
        assertEquals(1, results.stream().filter("LAYOUT_CONFLICT"::equals).count());
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM seat", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM audit", Integer.class));
    }

    @Test
    void concurrentSameKeyRetriesCreateOneSeatAndOneAudit() throws Exception {
        String body = body("layout", true);
        String key = UUID.randomUUID().toString();
        List<Callable<String>> attempts = new ArrayList<>();
        for (int n = 0; n < 12; n++) {
            attempts.add(() -> save("layout", body, key));
        }
        assertTrue(race(attempts).stream().allMatch("OK"::equals));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM seat", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM audit", Integer.class));
    }

    @Test
    void emptyZoneEditorsAndImportDoNotDeadlockOnGapLocks() throws Exception {
        for (int n = 0; n < 5; n++) {
            String zone = "empty" + n;
            jdbc.update("INSERT INTO zone (id, name, open_from, open_to) VALUES (?, ?, '08:00', '22:00')", zone, zone);
            String body = body(zone, true);
            List<String> results = race(List.of(
                    () -> save(zone, body, UUID.randomUUID().toString()),
                    () -> {
                        facilities.importSeats(zone, new MockMultipartFile("file", "a.csv", "text/csv",
                                "label\nImported\n".getBytes()), "导入", "layout-admin");
                        return "IMPORTED";
                    }));
            assertTrue(results.contains("IMPORTED"));
            assertTrue(results.contains("OK") || results.contains("LAYOUT_CONFLICT"));
            assertEquals(results.contains("OK") ? 2 : 1,
                    jdbc.queryForObject("SELECT COUNT(*) FROM seat WHERE zone_id = ?", Integer.class, zone));
        }
    }

    @Test
    void bookingAndLayoutSaveUseCompatibleLockOrderAndKeepSeatIdentity() throws Exception {
        String body = body("layout", false);
        long seat = jdbc.queryForObject("SELECT id FROM seat WHERE label = 'A-01'", Long.class);
        List<String> results = race(List.of(
                () -> save("layout", body, UUID.randomUUID().toString()),
                () -> {
                    bookings.create("layout-student", seat, OffsetDateTime.parse("2030-02-01T03:00:00Z"),
                            30, UUID.randomUUID().toString());
                    return "BOOKED";
                }));
        assertTrue(results.contains("OK") && results.contains("BOOKED"));
        assertEquals(seat, jdbc.queryForObject("SELECT seat_id FROM booking", Long.class));
        assertEquals("Renamed", jdbc.queryForObject("SELECT label FROM seat WHERE id = ?", String.class, seat));
        assertEquals(1, jdbc.queryForObject("SELECT capacity FROM zone WHERE id = 'layout'", Integer.class));
    }

    @Test
    void mysqlMigrationStoresImageAndEnforcesCoordinates() throws Exception {
        byte[] png = SeatLayoutHttpTest.encodedImage("png");
        layouts.save("layout", body("layout", false), new MockMultipartFile("image", "a.png", "image/png", png),
                UUID.randomUUID().toString(), "layout-admin");
        assertEquals(40, layouts.get("layout").image().width());
        assertEquals(png.length, layouts.image("layout", 1).bytes().length);
        DataAccessException range = assertThrows(DataAccessException.class,
                () -> jdbc.update("UPDATE seat SET layout_x = 1.5, layout_y = 0.5 WHERE zone_id = 'layout'"));
        assertTrue(range.getMessage().contains("ck_seat_layout_coordinates"));
        DataAccessException pair = assertThrows(DataAccessException.class,
                () -> jdbc.update("UPDATE seat SET layout_x = 0.5, layout_y = NULL WHERE zone_id = 'layout'"));
        assertTrue(pair.getMessage().contains("ck_seat_layout_coordinates"));
    }

    private String body(String zone, boolean create) {
        List<String> seats = jdbc.query("SELECT id, label FROM seat WHERE zone_id = ? ORDER BY id",
                (rs, n) -> "{\"id\":\"st_" + rs.getLong(1) + "\",\"label\":\""
                        + (create ? rs.getString(2) : rs.getString(2).equals("A-01") ? "Renamed" : rs.getString(2))
                        + "\"}", zone);
        List<String> all = new ArrayList<>(seats);
        if (create) {
            all.add("{\"label\":\"New\"}");
        }
        return "{\"version\":0,\"reason\":\"布局维护\",\"seats\":[" + String.join(",", all) + "]}";
    }

    private String save(String zone, String body, String key) {
        try {
            layouts.save(zone, body, null, key, "layout-admin");
            return "OK";
        } catch (ProblemException exception) {
            return exception.code();
        }
    }

    private static List<String> race(List<Callable<String>> attempts) throws Exception {
        CountDownLatch ready = new CountDownLatch(attempts.size());
        CountDownLatch begin = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(attempts.size())) {
            var futures = attempts.stream().map(attempt -> executor.submit(() -> {
                ready.countDown();
                assertTrue(begin.await(10, TimeUnit.SECONDS));
                return attempt.call();
            })).toList();
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            begin.countDown();
            List<String> results = new ArrayList<>();
            for (var future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        }
    }
}
