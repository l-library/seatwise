package com.seatwise.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:latency-sla;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class LatencyTest {

    private static final String STUDENT = "Bearer STUDENT:latency-user";
    private static final int REQUESTS = 100;
    private static final long INTERVAL_MILLIS = 50;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void resetDatabase() {
        jdbc.update("DELETE FROM audit");
        jdbc.update("DELETE FROM zone_closure");
        jdbc.update("DELETE FROM booking_rate_limit_bucket");
        jdbc.update("DELETE FROM idempotency_lock");
        jdbc.update("DELETE FROM idempotency");
        jdbc.update("DELETE FROM booking_event");
        jdbc.update("DELETE FROM credit_ledger");
        jdbc.update("DELETE FROM waiting_list_entry");
        jdbc.update("DELETE FROM booking");
        jdbc.update("DELETE FROM seat");
        jdbc.update("DELETE FROM zone");
        jdbc.update("""
                INSERT INTO zone (id, name, open_from, open_to, capacity, status)
                VALUES ('east', 'East', '08:00', '22:00', 10, 'ACTIVE')
                """);
        jdbc.update("""
                INSERT INTO seat (zone_id, label, status)
                VALUES ('east', 'E-01', 'ACTIVE')
                """);
    }

    @Test
    void regularReadEndpointsMeetLatencySlaAtTwentyRequestsPerSecond() throws Exception {
        OffsetDateTime slotStart = OffsetDateTime.now(ZoneOffset.UTC).plusDays(1)
                .withHour(10).withMinute(0).withSecond(0).withNano(0);
        ConcurrentLinkedQueue<Long> latencies = new ConcurrentLinkedQueue<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch completed = new CountDownLatch(REQUESTS);
        ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(20);
        long began = System.nanoTime();
        try {
            for (int index = 0; index < REQUESTS; index++) {
                int requestIndex = index;
                scheduler.schedule(() -> {
                    long start = System.nanoTime();
                    try {
                        MockHttpServletRequestBuilder request = switch (requestIndex % 3) {
                            case 0 -> get("/api/v1/zones");
                            case 1 -> get("/api/v1/zones/east/seats")
                                    .param("slot_start", slotStart.toString())
                                    .param("duration_minutes", "60");
                            default -> get("/api/v1/bookings")
                                    .param("page", "0")
                                    .param("size", "20");
                        };
                        mockMvc.perform(request.header("Authorization", STUDENT))
                                .andExpect(status().isOk());
                        latencies.add(System.nanoTime() - start);
                    } catch (Throwable thrown) {
                        failure.compareAndSet(null, thrown);
                    } finally {
                        completed.countDown();
                    }
                }, index * INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
            }
            assertTrue(completed.await(30, TimeUnit.SECONDS));
        } finally {
            scheduler.shutdownNow();
        }
        if (failure.get() != null) {
            throw new AssertionError("Latency request failed", failure.get());
        }
        long elapsedMillis = (System.nanoTime() - began) / 1_000_000;
        assertEquals(REQUESTS, latencies.size());
        List<Long> sorted = new ArrayList<>(latencies);
        Collections.sort(sorted);
        long p95 = sorted.get((int) Math.ceil(sorted.size() * 0.95) - 1) / 1_000_000;
        long p99 = sorted.get((int) Math.ceil(sorted.size() * 0.99) - 1) / 1_000_000;
        double requestsPerSecond = REQUESTS / (elapsedMillis / 1000.0);
        System.out.printf(Locale.ROOT,
                "LatencyTest: %.1f req/s, p95=%dms, p99=%dms%n",
                requestsPerSecond, p95, p99);
        assertTrue(p95 <= 300, "p95 exceeded 300ms: " + p95 + "ms");
        assertTrue(p99 <= 800, "p99 exceeded 800ms: " + p99 + "ms");
    }
}
