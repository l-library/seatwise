package com.seatwise.booking;

import com.seatwise.common.IdempotencyService;
import com.seatwise.ops.FeatureFlagService;
import com.seatwise.common.PageResponse;
import com.seatwise.common.Times;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Service
public class WaitlistService {

    private static final Logger log = LoggerFactory.getLogger(WaitlistService.class);
    private final BookingEngineService bookingEngineService;
    private final JdbcTemplate jdbcTemplate;
    private final ApplicationEventPublisher eventPublisher;
    private final IdempotencyService idempotencyService;
    private final FeatureFlagService featureFlags;
    private final Clock clock;

    public WaitlistService(
            BookingEngineService bookingEngineService,
            JdbcTemplate jdbcTemplate,
            ApplicationEventPublisher eventPublisher,
            IdempotencyService idempotencyService,
            FeatureFlagService featureFlags,
            ObjectProvider<Clock> clockProvider) {
        this.bookingEngineService = bookingEngineService;
        this.jdbcTemplate = jdbcTemplate;
        this.eventPublisher = eventPublisher;
        this.idempotencyService = idempotencyService;
        this.featureFlags = featureFlags;
        this.clock = clockProvider.getIfAvailable(Clock::systemUTC);
    }

    @Transactional
    public WaitlistEntry join(
            String userId,
            String zoneId,
            OffsetDateTime requestedStart,
            int durationMinutes) {
        if (!featureFlags.enabled("waitlist")) {
            throw new BookingEngineException("FEATURE_DISABLED", "Waitlist is disabled");
        }
        LocalDateTime start = requestedStart.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        if (durationMinutes < 30 || durationMinutes % 30 != 0
                || start.getMinute() % 30 != 0 || start.getSecond() != 0 || start.getNano() != 0) {
            throw new BookingEngineException("VALIDATION_FAILED", "Waitlist slots must align to 30 minutes");
        }
        // Keep this as the first database read in the transaction. A read view
        // opened before this lock could still miss entries committed by an
        // earlier join, so shared slot validation must run after it too.
        List<String> lockedZones = jdbcTemplate.query(
                "SELECT id FROM zone WHERE id = ? FOR UPDATE",
                (resultSet, rowNumber) -> resultSet.getString(1),
                zoneId);
        if (lockedZones.isEmpty()) {
            throw new BookingEngineException("NOT_FOUND", "Zone does not exist");
        }
        BookingEngineService.Policy policy = bookingEngineService.currentPolicy();
        if (durationMinutes > policy.singleBookingMinutes()) {
            throw new BookingEngineException("RULE_VIOLATION", "Waitlist duration exceeds policy");
        }
        int score = bookingEngineService.creditScore(userId);
        if (score < policy.creditThreshold() || bookingEngineService.hasActiveBooking(userId)) {
            throw new BookingEngineException("RULE_VIOLATION", "User is not eligible for the waitlist");
        }
        LocalDateTime end = start.plusMinutes(durationMinutes);
        Instant now = clock.instant();
        bookingEngineService.requireValidSlot(zoneId, start, end, now);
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
                statement.setObject(3, end);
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

    public PageResponse<WaitlistEntry> listForUser(String userId, int requestedPage, int requestedSize) {
        int size = Math.min(Math.max(requestedSize, 1), 100);
        int page = Math.max(requestedPage, 0);
        List<Long> ids = jdbcTemplate.query(
                """
                SELECT id FROM waiting_list_entry
                WHERE user_id = ? ORDER BY enqueued_at DESC, id DESC LIMIT ? OFFSET ?
                """,
                (resultSet, rowNumber) -> resultSet.getLong(1),
                userId,
                size,
                (long) page * size);
        List<WaitlistEntry> entries = ids.stream().map(this::getEntry).toList();
        Long total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM waiting_list_entry WHERE user_id = ?",
                Long.class,
                userId);
        return new PageResponse<>(entries, page, size, total == null ? 0 : total);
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
        return confirmWithReplay(entryId, userId, idempotencyKey).booking();
    }

    @Transactional
    public BookingEngineService.BookingResult confirmWithReplay(
            long entryId,
            String userId,
            String idempotencyKey) {
        requireIdempotencyKey(idempotencyKey);
        String businessKey = Long.toString(entryId);
        IdempotencyService.Replay replay = idempotencyService.claimClientKey(
                idempotencyKey, userId, "CONFIRM", businessKey).orElse(null);
        if (replay != null) {
            requireReplayOperation(replay, "CONFIRM");
            BookingEngineService.BookingRecord booking = replayBooking(replay);
            requireOwner(booking.userId(), userId);
            requireReplayBusinessKey(replay, businessKey);
            requireReplayVersion(replay, booking);
            return new BookingEngineService.BookingResult(booking, replay);
        }
        WaitlistEntry entry = getEntryForUpdate(entryId);
        requireOwner(entry, userId);
        BookingEngineService.BookingRecord booking = null;
        if (entry.offeredBookingId() != null) {
            booking = bookingEngineService.getBookingForUpdate(entry.offeredBookingId());
            Optional<IdempotencyService.Replay> businessReplay = idempotencyService.claimBusinessResult(
                    businessKey,
                    "CONFIRM",
                    Integer.toString(booking.policyVersion()));
            if (businessReplay.isPresent()) {
                BookingEngineService.BookingRecord replayedBooking = replayBooking(businessReplay.get());
                requireOwner(replayedBooking.userId(), userId);
                requireReplayVersion(businessReplay.get(), replayedBooking);
                return new BookingEngineService.BookingResult(replayedBooking, businessReplay.get());
            }
        }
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
        booking = bookingEngineService.getBooking(entry.offeredBookingId());
        idempotencyService.recordClientKey(
                idempotencyKey,
                businessKey,
                "CONFIRM",
                Integer.toString(booking.policyVersion()),
                Long.toString(booking.id()));
        return new BookingEngineService.BookingResult(booking, null);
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

    @Transactional
    public int processAvailableWaitlists(int requestedBatchSize, LocalDateTime now) {
        if (!featureFlags.enabled("waitlist")) {
            return 0;
        }
        int batchSize = Math.min(requestedBatchSize, 200);
        if (batchSize < 1) {
            throw new IllegalArgumentException("Batch size must be positive");
        }
        List<WaitlistSlot> slots = jdbcTemplate.query(
                """
                SELECT zone_id, slot_start, slot_end
                FROM waiting_list_entry
                WHERE status = 'WAITING' AND slot_start > ?
                GROUP BY zone_id, slot_start, slot_end
                ORDER BY MIN(enqueued_at), zone_id, slot_start
                LIMIT ?
                """,
                (resultSet, rowNumber) -> new WaitlistSlot(
                        resultSet.getString("zone_id"),
                        resultSet.getTimestamp("slot_start").toLocalDateTime(),
                        resultSet.getTimestamp("slot_end").toLocalDateTime()),
                now,
                batchSize);
        int offered = 0;
        for (WaitlistSlot slot : slots) {
            List<Long> seatIds = jdbcTemplate.query(
                    "SELECT id FROM seat WHERE zone_id = ? AND status = 'ACTIVE' ORDER BY label",
                    (resultSet, rowNumber) -> resultSet.getLong(1),
                    slot.zoneId());
            for (Long seatId : seatIds) {
                if (bookingEngineService.seatAvailable(seatId, slot.slotStart(), slot.slotEnd())
                        && tryOffer(new SeatReleasedEvent(
                                slot.zoneId(),
                                seatId,
                                slot.slotStart(),
                                slot.slotEnd()))) {
                    offered++;
                    break;
                }
            }
        }
        return offered;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onSeatReleased(SeatReleasedEvent event) {
        try {
            tryOffer(event);
        } catch (RuntimeException exception) {
            log.error(
                    "Could not process waitlist after seat {} was released for {}",
                    event.seatId(),
                    event.slotStart(),
                    exception);
        }
    }

    private boolean tryOffer(SeatReleasedEvent event) {
        if (!event.slotStart().isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
            return false;
        }
        List<Long> lockedSeats = jdbcTemplate.query(
                "SELECT id FROM seat WHERE id = ? AND status = 'ACTIVE' FOR UPDATE",
                (resultSet, rowNumber) -> resultSet.getLong(1),
                event.seatId());
        if (lockedSeats.isEmpty()) {
            return false;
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
                    || !bookingEngineService.seatAvailable(event.seatId(), event.slotStart(), event.slotEnd())) {
                continue;
            }
            BookingEngineService.BookingRecord offeredBooking = bookingEngineService.createWaitlistOffer(
                    entry.userId(),
                    event.seatId(),
                    entry.slotStart(),
                    entry.slotEnd(),
                    policy);
            jdbcTemplate.update(
                    """
                    UPDATE waiting_list_entry
                    SET status = 'OFFERED', offered_booking_id = ?, expires_at = ?
                    WHERE id = ? AND status = 'WAITING'
                    """,
                    offeredBooking.id(),
                    LocalDateTime.now(ZoneOffset.UTC).plusMinutes(policy.waitlistConfirmTimeoutMinutes()),
                    entryId);
            idempotencyService.recordBusinessResult(
                    Long.toString(entryId),
                    "WAITLIST_OFFER",
                    Integer.toString(policy.version()),
                    Long.toString(offeredBooking.id()));
            return true;
        }
        return false;
    }

    private void cancelOffer(WaitlistEntry entry) {
        if (entry.offeredBookingId() == null) {
            return;
        }
        bookingEngineService.cancelWaitlistOffer(entry.offeredBookingId());
        publishReleased(entry);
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
                SELECT id, zone_id, slot_start, slot_end, user_id, priority, status, enqueued_at,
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
                expiresAt == null ? null : expiresAt.toLocalDateTime(),
                resultSet.getTimestamp("enqueued_at").toLocalDateTime());
    }

    public MapView toView(WaitlistEntry entry) {
        String zoneName = jdbcTemplate.queryForObject(
                "SELECT name FROM zone WHERE id = ?",
                String.class,
                entry.zoneId());
        return new MapView(
                "wl_" + entry.id(),
                entry.zoneId(),
                zoneName,
                Times.utc(entry.slotStart()),
                Times.utc(entry.slotEnd()),
                entry.priority(),
                Times.utc(entry.enqueuedAt()),
                entry.status(),
                Times.utc(entry.expiresAt()));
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
            LocalDateTime expiresAt,
            LocalDateTime enqueuedAt) {
    }

    public record MapView(
            String id,
            String zoneId,
            String zoneName,
            String slotStart,
            String slotEnd,
            int priority,
            String enqueuedAt,
            String status,
            String expiresAt) {
    }

    private record WaitlistSlot(String zoneId, LocalDateTime slotStart, LocalDateTime slotEnd) {
    }


    private BookingEngineService.BookingRecord replayBooking(IdempotencyService.Replay replay) {
        String resultRef = replay.resultRef();
        if (resultRef == null || !resultRef.matches("[0-9]+")) {
            throw new BookingEngineException(
                    "IDEMPOTENCY_RESULT_UNAVAILABLE",
                    "历史幂等记录缺少可用的首次结果引用");
        }
        try {
            return bookingEngineService.getBookingForUpdate(Long.parseLong(resultRef));
        } catch (NumberFormatException exception) {
            throw new BookingEngineException(
                    "IDEMPOTENCY_RESULT_UNAVAILABLE",
                    "历史幂等记录缺少可用的首次结果引用");
        }
    }

    private static void requireReplayOperation(IdempotencyService.Replay replay, String expectedOperation) {
        if (!expectedOperation.equals(replay.operation())) {
            throw new BookingEngineException(
                    "VALIDATION_FAILED",
                    "Idempotency-Key has already been used for a different operation");
        }
    }

    private static void requireReplayBusinessKey(IdempotencyService.Replay replay, String expectedBusinessKey) {
        if (!expectedBusinessKey.equals(replay.businessKey())) {
            throw new BookingEngineException(
                    "VALIDATION_FAILED",
                    "Idempotency-Key has already been used for a different operation");
        }
    }

    private static void requireReplayVersion(
            IdempotencyService.Replay replay, BookingEngineService.BookingRecord booking) {
        if (!Integer.toString(booking.policyVersion()).equals(replay.version())) {
            throw new BookingEngineException(
                    "VALIDATION_FAILED",
                    "Idempotency-Key has already been used for a different operation");
        }
    }

}
