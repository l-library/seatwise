package com.seatwise.booking;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.seatwise.common.PublicIds;
import com.seatwise.credit.BookingCreditEntry;
import com.seatwise.credit.CreditService;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:booking-credit-http;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BookingCreditHttpTest {

    private static final LocalDateTime SLOT_START = LocalDateTime.parse("2026-06-03T02:00:00");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private CreditService creditService;

    private long seatId;

    @BeforeEach
    void resetDatabase() {
        jdbc.update("DELETE FROM appeal");
        jdbc.update("DELETE FROM audit");
        jdbc.update("DELETE FROM booking_rate_limit_bucket");
        jdbc.update("DELETE FROM idempotency_lock");
        jdbc.update("DELETE FROM idempotency");
        jdbc.update("DELETE FROM booking_event");
        jdbc.update("DELETE FROM credit_ledger");
        jdbc.update("DELETE FROM waiting_list_entry");
        jdbc.update("DELETE FROM booking");
        jdbc.update("DELETE FROM seat");
        jdbc.update("DELETE FROM zone");
        jdbc.update("INSERT INTO zone (id, name, open_from, open_to) VALUES ('east', 'East', '08:00', '22:00')");
        jdbc.update("INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-01', 'ACTIVE')");
        seatId = jdbc.queryForObject("SELECT id FROM seat WHERE label = 'E-01'", Long.class);
    }

    @Test
    void bookingWithoutCreditEntriesReturnsEmptyArray() throws Exception {
        long bookingId = insertBooking("student-a", "PENDING_CHECKIN");

        mockMvc.perform(getBooking("student-a", bookingId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.credit_entries").isArray())
                .andExpect(jsonPath("$.credit_entries.length()").value(0));

        mockMvc.perform(get("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:student-a"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].credit_entries").isArray())
                .andExpect(jsonPath("$.items[0].credit_entries.length()").value(0));
    }

    @Test
    void penaltyRewardAndMultipleBookingsAreMappedWithoutPolicyVersion() throws Exception {
        long penaltyBooking = insertBooking("student-a", "NO_SHOW");
        long rewardBooking = insertBooking("student-a", "FINISHED");
        long noEntryBooking = insertBooking("student-a", "FINISHED");
        insertLedger(penaltyBooking, "student-a", "NO_SHOW", "R_NO_SHOW", -5, null,
                "超过宽限期未签到", "2026-06-03T04:00:00", 1);
        insertLedger(rewardBooking, "student-a", "CHECK_OUT", "R_CHECK_OUT", 1, null,
                "按时主动离座", "2026-06-03T03:05:00", 1);

        mockMvc.perform(get("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:student-a"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(PublicIds.booking(noEntryBooking)))
                .andExpect(jsonPath("$.items[0].credit_entries.length()").value(0))
                .andExpect(jsonPath("$.items[1].id").value(PublicIds.booking(rewardBooking)))
                .andExpect(jsonPath("$.items[1].credit_entries.length()").value(1))
                .andExpect(jsonPath("$.items[1].credit_entries[0].reason_code").value("CHECK_OUT"))
                .andExpect(jsonPath("$.items[1].credit_entries[0].delta").value(1))
                .andExpect(jsonPath("$.items[1].credit_entries[0].reversed").value(false))
                .andExpect(jsonPath("$.items[1].credit_entries[0].appealable").value(false))
                .andExpect(jsonPath("$.items[1].credit_entries[0].policy_version").doesNotExist())
                .andExpect(jsonPath("$.items[2].id").value(PublicIds.booking(penaltyBooking)))
                .andExpect(jsonPath("$.items[2].credit_entries.length()").value(1))
                .andExpect(jsonPath("$.items[2].credit_entries[0].reason_code").value("NO_SHOW"))
                .andExpect(jsonPath("$.items[2].credit_entries[0].delta").value(-5))
                .andExpect(jsonPath("$.items[2].credit_entries[0].description").value("超过宽限期未签到"))
                .andExpect(jsonPath("$.items[2].credit_entries[0].reversed").value(false))
                .andExpect(jsonPath("$.items[2].credit_entries[0].appealable").value(true))
                .andExpect(jsonPath("$.items[2].credit_entries[0].policy_version").doesNotExist());
    }

    @Test
    void reversalIsMergedIntoOriginalEntryInsteadOfAddingASecondLine() throws Exception {
        long bookingId = insertBooking("student-a", "NO_SHOW");
        long original = insertLedger(bookingId, "student-a", "NO_SHOW", "R_NO_SHOW", -5, null,
                "超过宽限期未签到", "2026-06-03T04:00:00", 1);
        insertLedger(bookingId, "student-a", "NO_SHOW", "R_NO_SHOW", 5, original,
                "申诉撤销：系统故障", "2026-06-03T05:00:00", 1);
        insertAppeal(original, "student-a", "REVERSED", "2026-06-03T04:30:00");

        mockMvc.perform(getBooking("student-a", bookingId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.credit_entries.length()").value(1))
                .andExpect(jsonPath("$.credit_entries[0].id").value(PublicIds.ledger(original)))
                .andExpect(jsonPath("$.credit_entries[0].reason_code").value("NO_SHOW"))
                .andExpect(jsonPath("$.credit_entries[0].delta").value(-5))
                .andExpect(jsonPath("$.credit_entries[0].description").value("超过宽限期未签到"))
                .andExpect(jsonPath("$.credit_entries[0].reversed").value(true))
                .andExpect(jsonPath("$.credit_entries[0].appealable").value(false))
                .andExpect(jsonPath("$.credit_entries[0].appeal_status").value("REVERSED"))
                .andExpect(jsonPath("$.credit_entries[0].policy_version").doesNotExist())
                .andExpect(jsonPath("$.credit_entries[1]").doesNotExist())
                .andExpect(content().string(not(containsString("申诉撤销"))));
    }

    @Test
    void appealStatusReflectsLatestAppealOnRelevantEntry() throws Exception {
        long openBooking = insertBooking("student-a", "NO_SHOW");
        long rejectedBooking = insertBooking("student-a", "NO_SHOW");
        long latestBooking = insertBooking("student-a", "NO_SHOW");
        long openEntry = insertLedger(openBooking, "student-a", "NO_SHOW", "R_NO_SHOW", -5, null,
                "超过宽限期未签到", "2026-06-03T04:00:00", 1);
        long rejectedEntry = insertLedger(rejectedBooking, "student-a", "NO_SHOW", "R_NO_SHOW", -5, null,
                "超过宽限期未签到", "2026-06-03T04:05:00", 1);
        long latestEntry = insertLedger(latestBooking, "student-a", "NO_SHOW", "R_NO_SHOW", -5, null,
                "超过宽限期未签到", "2026-06-03T04:10:00", 1);
        insertAppeal(openEntry, "student-a", "OPEN", "2026-06-03T04:20:00");
        insertAppeal(rejectedEntry, "student-a", "REJECTED", "2026-06-03T04:25:00");
        insertAppeal(latestEntry, "student-a", "REJECTED", "2026-06-03T04:30:00");
        insertAppeal(latestEntry, "student-a", "OPEN", "2026-06-03T04:40:00");

        mockMvc.perform(getBooking("student-a", openBooking))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.credit_entries[0].appeal_status").value("OPEN"))
                .andExpect(jsonPath("$.credit_entries[0].appealable").value(true))
                .andExpect(jsonPath("$.credit_entries[0].reversed").value(false));

        mockMvc.perform(getBooking("student-a", rejectedBooking))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.credit_entries[0].appeal_status").value("REJECTED"))
                .andExpect(jsonPath("$.credit_entries[0].delta").value(-5));

        mockMvc.perform(getBooking("student-a", latestBooking))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.credit_entries[0].appeal_status").value("OPEN"));
    }

    @Test
    void otherStudentNeverReceivesAnotherStudentsCreditEntries() throws Exception {
        long ownerBooking = insertBooking("student-a", "NO_SHOW");
        long otherBooking = insertBooking("student-b", "FINISHED");
        long ownerEntry = insertLedger(ownerBooking, "student-a", "NO_SHOW", "R_NO_SHOW", -5, null,
                "超过宽限期未签到", "2026-06-03T04:00:00", 1);
        insertLedger(otherBooking, "student-b", "CHECK_OUT", "R_CHECK_OUT", 1, null,
                "按时主动离座", "2026-06-03T03:10:00", 1);

        Map<Long, List<BookingCreditEntry>> foreign =
                creditService.bookingCreditEntries("student-b", List.of(ownerBooking));
        assertTrue(foreign.get(ownerBooking).isEmpty());

        mockMvc.perform(getBooking("student-b", ownerBooking))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                .andExpect(content().string(not(containsString(PublicIds.ledger(ownerEntry)))))
                .andExpect(content().string(not(containsString("credit_entries"))));

        mockMvc.perform(get("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:student-b"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(PublicIds.booking(otherBooking)))
                .andExpect(jsonPath("$.items[0].credit_entries.length()").value(1))
                .andExpect(jsonPath("$.items[0].credit_entries[0].delta").value(1))
                .andExpect(content().string(not(containsString(PublicIds.ledger(ownerEntry)))));
    }

    @Test
    void releaseResponseIncludesNewlyGeneratedEntryAndKeepsPolicyVersionInternal() throws Exception {
        long bookingId = insertBooking("student-a", "IN_USE");

        mockMvc.perform(post("/api/v1/bookings/" + PublicIds.booking(bookingId) + "/release")
                        .header("Authorization", "Bearer STUDENT:student-a")
                        .header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Idempotent-Replay"))
                .andExpect(jsonPath("$.state").value("FINISHED"))
                .andExpect(jsonPath("$.credit_entries.length()").value(1))
                .andExpect(jsonPath("$.credit_entries[0].reason_code").value("CHECK_OUT"))
                .andExpect(jsonPath("$.credit_entries[0].delta").value(1))
                .andExpect(jsonPath("$.credit_entries[0].reversed").value(false))
                .andExpect(jsonPath("$.credit_entries[0].appealable").value(false))
                .andExpect(jsonPath("$.credit_entries[0].policy_version").doesNotExist());

        assertEquals(1, jdbc.queryForObject(
                "SELECT policy_version FROM credit_ledger WHERE booking_id = ?",
                Integer.class, Long.toString(bookingId)));

        mockMvc.perform(getBooking("student-a", bookingId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.credit_entries.length()").value(1))
                .andExpect(jsonPath("$.credit_entries[0].delta").value(1))
                .andExpect(jsonPath("$.credit_entries[0].policy_version").doesNotExist());
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder getBooking(
            String user, long bookingId) {
        return get("/api/v1/bookings/" + PublicIds.booking(bookingId))
                .header("Authorization", "Bearer STUDENT:" + user);
    }

    private long insertBooking(String user, String state) {
        jdbc.update("""
                INSERT INTO booking
                    (user_id, seat_id, slot_start, slot_end, state, policy_version,
                     grace_period_minutes, check_in_deadline)
                VALUES (?, ?, ?, ?, ?, 1, 15, ?)
                """, user, seatId, SLOT_START, SLOT_START.plusHours(1), state,
                SLOT_START.plusMinutes(15));
        return jdbc.queryForObject("SELECT MAX(id) FROM booking", Long.class);
    }

    private long insertLedger(
            long bookingId,
            String user,
            String reason,
            String ruleCode,
            int delta,
            Long reversalOf,
            String description,
            String occurredAt,
            int policyVersion) {
        jdbc.update("""
                INSERT INTO credit_ledger
                    (user_id, reason, rule_code, booking_id, policy_version, delta,
                     reversal_of, description, idempotency_key, at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, user, reason, ruleCode, Long.toString(bookingId), policyVersion, delta,
                reversalOf, description, UUID.randomUUID().toString(), LocalDateTime.parse(occurredAt));
        return jdbc.queryForObject("SELECT MAX(id) FROM credit_ledger", Long.class);
    }

    private void insertAppeal(long ledgerEntryId, String user, String status, String createdAt) {
        String decision = switch (status) {
            case "REVERSED" -> "REVERSE";
            case "REJECTED" -> "REJECT";
            default -> null;
        };
        LocalDateTime decidedAt = decision == null ? null : LocalDateTime.parse(createdAt);
        jdbc.update("""
                INSERT INTO appeal
                    (ledger_entry_id, user_id, reason_type, description, status,
                     decision, reply, decided_by, decided_at, created_at)
                VALUES (?, ?, 'SYSTEM_ERROR', '系统记录有误', ?, ?, ?, ?, ?, ?)
                """, ledgerEntryId, user, status, decision,
                decision == null ? null : "已核实处理",
                decision == null ? null : "admin-1",
                decidedAt, LocalDateTime.parse(createdAt));
    }
}
