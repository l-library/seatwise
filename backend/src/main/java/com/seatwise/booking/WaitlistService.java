package com.seatwise.booking;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Service
public class WaitlistService {

    private final BookingEngineService bookingEngineService;
    private final JdbcTemplate jdbcTemplate;
    private final ApplicationEventPublisher eventPublisher;

    public WaitlistService(
            BookingEngineService bookingEngineService,
            JdbcTemplate jdbcTemplate,
            ApplicationEventPublisher eventPublisher) {
        this.bookingEngineService = bookingEngineService;
        this.jdbcTemplate = jdbcTemplate;
        this.eventPublisher = eventPublisher;
    }

    @Transactional
    public WaitlistEntry join(
            String userId,
            String zoneId,
            OffsetDateTime requestedStart,
            int durationMinutes) {
        LocalDateTime start = requestedStart.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        if (durationMinutes < 30 || durationMinutes % 30 != 0
                || start.getMinute() % 30 != 0 || start.getSecond() != 0 || start.getNano() != 0) {
            throw new BookingEngineException("VALIDATION_FAILED", "Waitlist slots must align to 30 minutes");
        }
        BookingEngineService.Policy policy = bookingEngineService.currentPolicy();
        if (durationMinutes > policy.singleBookingMinutes()) {
            throw new BookingEngineException("RULE_VIOLATION", "Waitlist duration exceeds policy");
        }
        int score = bookingEngineService.creditScore(userId);
        if (score < policy.creditThreshold() || bookingEngineService.hasActiveBooking(userId)) {
            throw new BookingEngineException("RULE_VIOLATION", "User is not eligible for the waitlist");
        }
        List<String> lockedZones = jdbcTemplate.query(
                "SELECT id FROM zone WHERE id = ? FOR UPDATE",
                (resultSet, rowNumber) -> resultSet.getString(1),
                zoneId);
        if (lockedZones.isEmpty()) {
            throw new BookingEngineException("NOT_FOUND", "Zone does not exist");
        }
        Integer queued = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM waiting_list_entry
                WHERE zone_id = ? AND slot_start = ? AND status IN ('WAITING', 'OFFERED')
                """,
                Integer.class,
                zoneId,
                start);
        if (queued != null && queued >= policy.waitlistCapacity()) {
            throw new BookingEngineException("WAITLIST_FULL", "Waitlist capacity has been reached");
        }

        int priority = priorityForScore(policy.creditPriorityTiers(), score);
        KeyHolder keyHolder = new GeneratedKeyHolder();
        try {
            jdbcTemplate.update(connection -> {
                java.sql.PreparedStatement statement = connection.prepareStatement(
                        """
                        INSERT INTO waiting_list_entry
                            (zone_id, slot_start, slot_end, user_id, priority, status)
                        VALUES (?, ?, ?, ?, ?, 'WAITING')
                        """,
                        new String[] {"id"});
                statement.setString(1, zoneId);
                statement.setObject(2, start);
                statement.setObject(3, start.plusMinutes(durationMinutes));
                statement.setString(4, userId);
                statement.setInt(5, priority);
                return statement;
            }, keyHolder);
        } catch (DuplicateKeyException exception) {
            throw new BookingEngineException("WAITLIST_ALREADY_JOINED", "User is already on this waitlist");
        }
        Number id = keyHolder.getKey();
        if (id == null) {
            throw new IllegalStateException("Database did not return the waitlist entry ID");
        }
        return getEntry(id.longValue());
    }

    @Transactional
    public void leave(long entryId, String userId) {
        WaitlistEntry entry = getEntryForUpdate(entryId);
        requireOwner(entry, userId);
        if (!"WAITING".equals(entry.status()) && !"OFFERED".equals(entry.status())) {
            throw new BookingEngineException("BOOKING_STATE_CONFLICT", "Waitlist entry is no longer active");
        }
        if (entry.offeredBookingId() != null) {
            cancelOffer(entry);
        }
        jdbcTemplate.update(
                "UPDATE waiting_list_entry SET status = 'CANCELLED' WHERE id = ?",
                entryId);
    }

    @Transactional
    public BookingEngineService.BookingRecord confirm(
            long entryId,
            String userId,
            String idempotencyKey) {
        requireIdempotencyKey(idempotencyKey);
        Replay replay = findReplay(idempotencyKey);
        if (replay != null) {
            if (!"CONFIRM".equals(replay.operation())) {
                throw new BookingEngineException(
                        "VALIDATION_FAILED",
                        "Idempotency-Key has already been used for a different operation");
            }
            BookingEngineService.BookingRecord booking = bookingEngineService.getBooking(replay.bookingId());
            requireOwner(booking.userId(), userId);
            return booking;
        }
        WaitlistEntry entry = getEntryForUpdate(entryId);
        requireOwner(entry, userId);
        if (!"OFFERED".equals(entry.status()) || entry.offeredBookingId() == null
                || entry.expiresAt() == null || !entry.expiresAt().isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
            throw new BookingEngineException("BOOKING_STATE_CONFLICT", "Waitlist offer is no longer valid");
        }
        int updated = jdbcTemplate.update(
                "UPDATE waiting_list_entry SET status = 'CONFIRMED' WHERE id = ? AND status = 'OFFERED'",
                entryId);
        if (updated != 1) {
            throw new BookingEngineException("BOOKING_STATE_CONFLICT", "Waitlist offer is no longer valid");
        }
        BookingEngineService.BookingRecord booking = bookingEngineService.getBooking(entry.offeredBookingId());
        jdbcTemplate.update(
                """
                INSERT INTO idempotency (client_key, business_key, op, version, result_ref)
                VALUES (?, ?, 'CONFIRM', ?, ?)
                """,
                idempotencyKey,
                Long.toString(entryId),
                Integer.toString(booking.policyVersion()),
                Long.toString(booking.id()));
        return booking;
    }

    @Transactional
    public int expireOffers(int requestedBatchSize, LocalDateTime now) {
        if (requestedBatchSize < 1) {
            throw new IllegalArgumentException("Batch size must be positive");
        }
        int batchSize = Math.min(requestedBatchSize, 200);
        List<Long> expiredIds = jdbcTemplate.query(
                """
                SELECT id FROM waiting_list_entry
                WHERE status = 'OFFERED' AND expires_at <= ?
                ORDER BY expires_at, id LIMIT ?
                """,
                (resultSet, rowNumber) -> resultSet.getLong(1),
                now,
                batchSize);
        int expired = 0;
        for (Long entryId : expiredIds) {
            WaitlistEntry entry = getEntryForUpdate(entryId);
            if ("OFFERED".equals(entry.status()) && !entry.expiresAt().isAfter(now)) {
                cancelOffer(entry);
                jdbcTemplate.update(
                        "UPDATE waiting_list_entry SET status = 'EXPIRED' WHERE id = ? AND status = 'OFFERED'",
                        entryId);
                expired++;
            }
        }
        return expired;
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    @Transactional
    public void onSeatReleased(SeatReleasedEvent event) {
        if (!event.slotStart().isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
            return;
        }
        List<Long> lockedSeats = jdbcTemplate.query(
                "SELECT id FROM seat WHERE id = ? AND status = 'ACTIVE' FOR UPDATE",
                (resultSet, rowNumber) -> resultSet.getLong(1),
                event.seatId());
        if (lockedSeats.isEmpty()) {
            return;
        }
        BookingEngineService.Policy policy = bookingEngineService.currentPolicy();
        List<Long> queue = jdbcTemplate.query(
                """
                SELECT id FROM waiting_list_entry
                WHERE zone_id = ? AND slot_start = ? AND slot_end = ? AND status = 'WAITING'
                ORDER BY priority DESC, enqueued_at, id LIMIT 200 FOR UPDATE
                """,
                (resultSet, rowNumber) -> resultSet.getLong(1),
                event.zoneId(),
                event.slotStart(),
                event.slotEnd());
        for (Long entryId : queue) {
            WaitlistEntry entry = getEntryForUpdate(entryId);
            if (bookingEngineService.hasActiveBooking(entry.userId())
                    || bookingEngineService.creditScore(entry.userId()) < policy.creditThreshold()) {
                jdbcTemplate.update(
                        "UPDATE waiting_list_entry SET status = 'EXPIRED' WHERE id = ? AND status = 'WAITING'",
                        entryId);
                continue;
            }
            int duration = Math.toIntExact(Duration.between(event.slotStart(), event.slotEnd()).toMinutes());
            if (duration > policy.singleBookingMinutes()
                    || bookingEngineService.dailyMinutes(entry.userId(), event.slotStart()) + duration
                            > policy.dailyBookingMinutes()
                    || !seatAvailable(event.seatId(), event.slotStart(), event.slotEnd())) {
                continue;
            }
            long bookingId = createOffer(entry, event.seatId(), policy);
            jdbcTemplate.update(
                    """
                    UPDATE waiting_list_entry
                    SET status = 'OFFERED', offered_booking_id = ?, expires_at = ?
                    WHERE id = ? AND status = 'WAITING'
                    """,
                    bookingId,
                    LocalDateTime.now(ZoneOffset.UTC).plusMinutes(policy.waitlistConfirmTimeoutMinutes()),
                    entryId);
            jdbcTemplate.update(
                    "INSERT INTO booking_event (booking_id, event, actor) VALUES (?, 'WAITLIST_OFFERED', 'worker')",
                    bookingId);
            jdbcTemplate.update(
                    """
                    INSERT INTO idempotency (business_key, op, version, result_ref)
                    VALUES (?, 'WAITLIST_OFFER', ?, ?)
                    """,
                    Long.toString(entryId),
                    Integer.toString(policy.version()),
                    Long.toString(bookingId));
            return;
        }
    }

    private long createOffer(
            WaitlistEntry entry,
            long seatId,
            BookingEngineService.Policy policy) {
        LocalDateTime deadline = entry.slotStart().plusMinutes(policy.gracePeriodMinutes());
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            java.sql.PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO booking
                        (user_id, seat_id, slot_start, slot_end, state, policy_version,
                         grace_period_minutes, check_in_deadline)
                    VALUES (?, ?, ?, ?, 'PENDING_CHECKIN', ?, ?, ?)
                    """,
                    new String[] {"id"});
            statement.setString(1, entry.userId());
            statement.setLong(2, seatId);
            statement.setObject(3, entry.slotStart());
            statement.setObject(4, entry.slotEnd());
            statement.setInt(5, policy.version());
            statement.setInt(6, policy.gracePeriodMinutes());
            statement.setObject(7, deadline);
            return statement;
        }, keyHolder);
        Number id = keyHolder.getKey();
        if (id == null) {
            throw new IllegalStateException("Database did not return the offered booking ID");
        }
        return id.longValue();
    }

    private boolean seatAvailable(long seatId, LocalDateTime start, LocalDateTime end) {
        Integer active = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM seat WHERE id = ? AND status = 'ACTIVE'",
                Integer.class,
                seatId);
        if (active == null || active == 0) {
            return false;
        }
        Integer count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM booking
                WHERE seat_id = ? AND state IN ('PENDING_CHECKIN', 'IN_USE', 'AWAY')
                  AND slot_start < ? AND slot_end > ?
                """,
                Integer.class,
                seatId,
                end,
                start);
        return count != null && count == 0;
    }

    private void cancelOffer(WaitlistEntry entry) {
        if (entry.offeredBookingId() == null) {
            return;
        }
        int updated = jdbcTemplate.update(
                """
                UPDATE booking SET state = 'CANCELLED', settle_reason = 'USER_CANCEL',
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND state = 'PENDING_CHECKIN'
                """,
                entry.offeredBookingId());
        if (updated == 1) {
            jdbcTemplate.update(
                    "INSERT INTO booking_event (booking_id, event, actor) "
                            + "VALUES (?, 'WAITLIST_OFFER_CANCELLED', 'worker')",
                    entry.offeredBookingId());
            publishReleased(entry);
        }
    }

    private void publishReleased(WaitlistEntry entry) {
        if (entry.offeredBookingId() == null) {
            return;
        }
        BookingEngineService.BookingRecord booking = bookingEngineService.getBooking(entry.offeredBookingId());
        eventPublisher.publishEvent(new SeatReleasedEvent(
                booking.zoneId(),
                booking.seatId(),
                booking.slotStart(),
                booking.slotEnd()));
    }

    private WaitlistEntry getEntry(long entryId) {
        return jdbcTemplate.queryForObject(waitlistQuery() + " WHERE id = ?", this::mapEntry, entryId);
    }

    private WaitlistEntry getEntryForUpdate(long entryId) {
        return jdbcTemplate.queryForObject(
                waitlistQuery() + " WHERE id = ? FOR UPDATE",
                this::mapEntry,
                entryId);
    }

    private static String waitlistQuery() {
        return """
                SELECT id, zone_id, slot_start, slot_end, user_id, priority, status,
                       offered_booking_id, expires_at
                FROM waiting_list_entry
                """;
    }

    private WaitlistEntry mapEntry(java.sql.ResultSet resultSet, int rowNumber)
            throws java.sql.SQLException {
        long offeredBookingId = resultSet.getLong("offered_booking_id");
        Long nullableBookingId = resultSet.wasNull() ? null : offeredBookingId;
        java.sql.Timestamp expiresAt = resultSet.getTimestamp("expires_at");
        return new WaitlistEntry(
                resultSet.getLong("id"),
                resultSet.getString("zone_id"),
                resultSet.getTimestamp("slot_start").toLocalDateTime(),
                resultSet.getTimestamp("slot_end").toLocalDateTime(),
                resultSet.getString("user_id"),
                resultSet.getInt("priority"),
                resultSet.getString("status"),
                nullableBookingId,
                expiresAt == null ? null : expiresAt.toLocalDateTime());
    }

    private Replay findReplay(String key) {
        List<Replay> results = jdbcTemplate.query(
                "SELECT op, result_ref FROM idempotency WHERE client_key = ?",
                (resultSet, rowNumber) -> new Replay(
                        resultSet.getString("op"),
                        Long.valueOf(resultSet.getString("result_ref"))),
                key);
        return results.isEmpty() ? null : results.get(0);
    }

    private static int priorityForScore(List<BookingEngineService.CreditTier> tiers, int score) {
        List<BookingEngineService.CreditTier> ordered = new ArrayList<>(tiers);
        ordered.sort((first, second) -> Integer.compare(second.minimumScore(), first.minimumScore()));
        for (int index = 0; index < ordered.size(); index++) {
            if (score >= ordered.get(index).minimumScore()) {
                return ordered.size() - index;
            }
        }
        return 0;
    }

    private static void requireOwner(WaitlistEntry entry, String userId) {
        requireOwner(entry.userId(), userId);
    }

    private static void requireOwner(String ownerId, String userId) {
        if (!ownerId.equals(userId)) {
            throw new BookingEngineException("FORBIDDEN", "Resource belongs to another user");
        }
    }

    private static void requireIdempotencyKey(String key) {
        try {
            UUID.fromString(key);
        } catch (IllegalArgumentException | NullPointerException exception) {
            throw new BookingEngineException("VALIDATION_FAILED", "Idempotency-Key must be a UUID");
        }
    }

    public record WaitlistEntry(
            long id,
            String zoneId,
            LocalDateTime slotStart,
            LocalDateTime slotEnd,
            String userId,
            int priority,
            String status,
            Long offeredBookingId,
            LocalDateTime expiresAt) {
    }

    private record Replay(String operation, long bookingId) {
    }
}
