package com.seatwise.booking;

import com.seatwise.audit.AuditWriter;
import com.seatwise.common.PageResponse;
import com.seatwise.common.PublicIds;
import com.seatwise.common.Times;
import com.seatwise.common.IdempotencyService;
import com.seatwise.credit.CreditLedgerService;
import com.seatwise.credit.CreditRule;
import com.seatwise.credit.CreditRules;
import com.seatwise.credit.CreditService;
import com.seatwise.policy.PolicyService;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.time.format.DateTimeFormatter;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BookingEngineService {

    private static final String ACTIVE_STATES = "'PENDING_CHECKIN', 'IN_USE', 'AWAY'";
    private static final RowMapper<BookingRecord> BOOKING_MAPPER = (resultSet, rowNumber) ->
            new BookingRecord(
                    resultSet.getLong("id"),
                    resultSet.getString("user_id"),
                    resultSet.getLong("seat_id"),
                    resultSet.getString("zone_id"),
                    resultSet.getString("zone_name"),
                    resultSet.getString("seat_label"),
                    resultSet.getTimestamp("slot_start").toLocalDateTime(),
                    resultSet.getTimestamp("slot_end").toLocalDateTime(),
                    BookingState.valueOf(resultSet.getString("state")),
                    resultSet.getString("settle_reason") == null
                            ? null
                            : SettleReason.valueOf(resultSet.getString("settle_reason")),
                    resultSet.getInt("policy_version"),
                    resultSet.getInt("grace_period_minutes"),
                    resultSet.getTimestamp("check_in_deadline").toLocalDateTime(),
                    resultSet.getTimestamp("created_at").toLocalDateTime());

    private final JdbcTemplate jdbcTemplate;
    private final SeatCodeVerifier seatCodeVerifier;
    private final ApplicationEventPublisher eventPublisher;
    private final IdempotencyService idempotencyService;
    private final CreditService creditService;
    private final CreditLedgerService creditLedgerService;
    private final PolicyService policyService;
    private final AuditWriter auditWriter;
    private final boolean oversellEnabled;

    public BookingEngineService(
            JdbcTemplate jdbcTemplate,
            SeatCodeVerifier seatCodeVerifier,
            ApplicationEventPublisher eventPublisher,
            CreditService creditService,
            CreditLedgerService creditLedgerService,
            PolicyService policyService,
            AuditWriter auditWriter,
            IdempotencyService idempotencyService,
            @Value("${seatwise.booking.oversell.enabled:false}") boolean oversellEnabled) {
        this.jdbcTemplate = jdbcTemplate;
        this.seatCodeVerifier = seatCodeVerifier;
        this.eventPublisher = eventPublisher;
        this.creditService = creditService;
        this.creditLedgerService = creditLedgerService;
        this.policyService = policyService;
        this.auditWriter = auditWriter;
        this.idempotencyService = idempotencyService;
        this.oversellEnabled = oversellEnabled;
    }

    @Transactional
    public BookingRecord create(
            String userId,
            long seatId,
            OffsetDateTime requestedStart,
            int durationMinutes,
            String idempotencyKey) {
        requireIdempotencyKey(idempotencyKey);
        LocalDateTime start = requestedStart.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        if (durationMinutes < 30 || durationMinutes % 30 != 0
                || start.getMinute() % 30 != 0 || start.getSecond() != 0 || start.getNano() != 0) {
            throw new BookingEngineException("VALIDATION_FAILED", "Booking slots must align to 30 minutes");
        }

        IdempotencyService.Replay replay = idempotencyService.findClientKey(idempotencyKey).orElse(null);
        if (replay != null) {
            requireReplayOperation(replay, "CREATE");
            BookingRecord booking = getBooking(Long.parseLong(replay.resultRef()));
            if (!booking.userId().equals(userId)) {
                throw new BookingEngineException("FORBIDDEN", "Idempotency key belongs to another user");
            }
            return booking;
        }

        Policy policy = currentPolicy();
        Optional<String> businessReplay = idempotencyService.findBusinessResult(
                userId + ":" + seatId + ":" + start,
                "CREATE",
                Integer.toString(policy.version()));
        if (businessReplay.isPresent()) {
            return getBooking(Long.parseLong(businessReplay.get()));
        }
        if (durationMinutes > policy.singleBookingMinutes()) {
            throw ruleViolation("DURATION_EXCEEDED", "Single booking duration exceeds policy");
        }
        if (creditScore(userId) < policy.creditThreshold()) {
            throw ruleViolation("CREDIT_TOO_LOW", "Credit score is below the booking threshold");
        }
        if (hasActiveBooking(userId)) {
            throw ruleViolation("ACTIVE_BOOKING_EXISTS", "User already has an active booking");
        }
        LocalDateTime end = start.plusMinutes(durationMinutes);
        if (dailyMinutes(userId, start) + durationMinutes > policy.dailyBookingMinutes()) {
            throw ruleViolation("DAILY_LIMIT_EXCEEDED", "Daily booking duration exceeds policy");
        }

        Seat seat = lockSeat(seatId);
        if (!"ACTIVE".equals(seat.status())) {
            throw ruleViolation("SEAT_NOT_AVAILABLE", "Seat is not active");
        }
        lockZone(seat.zoneId());
        if (quotaFull(seat.zoneId(), start, end, policy)) {
            throw new BookingEngineException(
                    "RULE_VIOLATION",
                    "Zone capacity is full for the requested slot",
                    Map.of(
                            "violations", List.of(Map.of(
                                    "code", "QUOTA_FULL",
                                    "message", "该区域此时段已达到预约配额")),
                            "suggested_slots", suggestedSlots(seat.zoneId(), requestedStart, durationMinutes)));
        }
        if (hasOverlappingBooking(seatId, start, end)) {
            throw new BookingEngineException(
                    "SEAT_TAKEN",
                    "Seat is already booked for an overlapping time",
                    availableAlternatives(seat.zoneId(), start, end, seatId));
        }

        LocalDateTime deadline = start.plusMinutes(policy.gracePeriodMinutes());
        long bookingId;
        try {
            bookingId = insertBooking(
                    """
                    INSERT INTO booking
                        (user_id, seat_id, slot_start, slot_end, state, policy_version,
                         grace_period_minutes, check_in_deadline)
                    VALUES (?, ?, ?, ?, 'PENDING_CHECKIN', ?, ?, ?)
                    """,
                    userId,
                    seatId,
                    start,
                    end,
                    policy.version(),
                    policy.gracePeriodMinutes(),
                    deadline);
        } catch (DuplicateKeyException exception) {
            Optional<String> concurrentReplay = idempotencyService.findBusinessResultForUpdate(
                    userId + ":" + seatId + ":" + start,
                    "CREATE",
                    Integer.toString(policy.version()));
            if (concurrentReplay.isPresent()) {
                return getBooking(Long.parseLong(concurrentReplay.get()));
            }
            if (hasActiveBookingForUpdate(userId)) {
                throw ruleViolation("ACTIVE_BOOKING_EXISTS", "User already has an active booking");
            }
            if (hasOverlappingBookingForUpdate(seatId, start, end)) {
                throw new BookingEngineException(
                        "SEAT_TAKEN",
                        "Seat is already booked for an overlapping time",
                        availableAlternatives(seat.zoneId(), start, end, seatId));
            }
            throw exception;
        }
        insertEvent(bookingId, "BOOKING_CREATED", userId);
        insertIdempotency(
                idempotencyKey,
                userId + ":" + seatId + ":" + start,
                "CREATE",
                Integer.toString(policy.version()),
                bookingId);
        return getBooking(bookingId);
    }

    @Transactional
    public BookingRecord checkIn(long bookingId, String userId, String seatCode, String idempotencyKey) {
        return transition(
                bookingId,
                userId,
                idempotencyKey,
                "CHECK_IN",
                booking -> {
                    if (booking.state() != BookingState.PENDING_CHECKIN) {
                        throw stateConflict(booking);
                    }
                    LocalDateTime now = utcNow();
                    if (now.isAfter(booking.checkInDeadline())) {
                        throw new BookingEngineException("BOOKING_STATE_CONFLICT", "Check-in deadline has passed");
                    }
                    if (!seatCodeVerifier.isValid(
                            seatCode,
                            booking.id(),
                            booking.seatId(),
                            now.toInstant(ZoneOffset.UTC))) {
                        throw new BookingEngineException("SEAT_CODE_INVALID", "Seat code is invalid or expired");
                    }
                    updateBookingState(booking, BookingStateMachine.transition(
                            booking.state(),
                            BookingAction.CHECK_IN), null, userId);
                });
    }

    @Transactional
    public BookingRecord startAway(long bookingId, String userId, String idempotencyKey) {
        return transition(bookingId, userId, idempotencyKey, "AWAY", booking -> {
            BookingState next = BookingStateMachine.transition(booking.state(), BookingAction.START_AWAY);
            updateBookingState(booking, next, null, userId);
            jdbcTemplate.update("UPDATE booking SET away_started_at = ? WHERE id = ?", utcNow(), bookingId);
        });
    }

    @Transactional
    public BookingRecord returnFromAway(long bookingId, String userId, String idempotencyKey) {
        return transition(bookingId, userId, idempotencyKey, "RETURN", booking -> {
            if (booking.state() != BookingState.AWAY) {
                throw stateConflict(booking);
            }
            Policy policy = policyForVersion(booking.policyVersion());
            LocalDateTime awayStartedAt = jdbcTemplate.queryForObject(
                    "SELECT away_started_at FROM booking WHERE id = ?",
                    LocalDateTime.class,
                    bookingId);
            if (!awayStartedAt.plusMinutes(policy.awayTimeoutMinutes()).isAfter(utcNow())) {
                throw new BookingEngineException("BOOKING_STATE_CONFLICT", "Away timeout has passed");
            }
            updateBookingState(
                    booking,
                    BookingStateMachine.transition(booking.state(), BookingAction.RETURN_FROM_AWAY),
                    null,
                    userId);
            jdbcTemplate.update("UPDATE booking SET away_started_at = NULL WHERE id = ?", bookingId);
        });
    }

    @Transactional
    public BookingRecord release(long bookingId, String userId, String idempotencyKey) {
        return transition(bookingId, userId, idempotencyKey, SettleReason.CHECK_OUT.name(), booking -> {
            if (booking.state() != BookingState.IN_USE && booking.state() != BookingState.AWAY) {
                throw stateConflict(booking);
            }
            settle(booking, SettleReason.CHECK_OUT, userId);
        });
    }

    @Transactional
    public BookingRecord cancel(long bookingId, String userId, String idempotencyKey) {
        return transition(bookingId, userId, idempotencyKey, SettleReason.USER_CANCEL.name(), booking -> {
            if (booking.state() != BookingState.PENDING_CHECKIN) {
                throw stateConflict(booking);
            }
            settle(booking, SettleReason.USER_CANCEL, userId);
        });
    }

    @Transactional
    public BookingRecord forceRelease(
            long bookingId,
            String operatorId,
            String reason,
            String idempotencyKey) {
        if (reason == null || reason.isBlank()) {
            throw new BookingEngineException("VALIDATION_FAILED", "A force-release reason is required");
        }
        return transition(bookingId, operatorId, idempotencyKey, SettleReason.FORCED_RELEASE.name(), booking -> {
            if (!BookingStateMachine.canSettle(booking.state(), SettleReason.FORCED_RELEASE)) {
                throw stateConflict(booking);
            }
            settle(booking, SettleReason.FORCED_RELEASE, operatorId);
            auditWriter.record(
                    operatorId,
                    "FORCE_RELEASE_BOOKING",
                    "BOOKING",
                    Long.toString(bookingId),
                    reason,
                    Map.of("previous_state", booking.state().name()));
        });
    }

    @Transactional
    BookingRecord createWaitlistOffer(
            String userId,
            long seatId,
            LocalDateTime slotStart,
            LocalDateTime slotEnd,
            Policy policy) {
        LocalDateTime deadline = slotStart.plusMinutes(policy.gracePeriodMinutes());
        long bookingId = insertBooking(
                """
                INSERT INTO booking
                    (user_id, seat_id, slot_start, slot_end, state, policy_version,
                     grace_period_minutes, check_in_deadline)
                VALUES (?, ?, ?, ?, 'PENDING_CHECKIN', ?, ?, ?)
                """,
                userId,
                seatId,
                slotStart,
                slotEnd,
                policy.version(),
                policy.gracePeriodMinutes(),
                deadline);
        insertEvent(bookingId, "WAITLIST_OFFERED", "worker");
        return getBooking(bookingId);
    }

    @Transactional
    void cancelWaitlistOffer(long bookingId) {
        BookingRecord booking = getBookingForUpdate(bookingId);
        if (booking.state() == BookingState.PENDING_CHECKIN) {
            settle(booking, SettleReason.USER_CANCEL, "worker");
            insertEvent(bookingId, "WAITLIST_OFFER_CANCELLED", "worker");
        }
    }

    @Transactional
    public int releaseExpiredBookings(int requestedBatchSize, Instant now) {
        if (requestedBatchSize < 1) {
            throw new IllegalArgumentException("Batch size must be positive");
        }
        int batchSize = Math.min(requestedBatchSize, 200);
        LocalDateTime timestamp = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        List<Long> pending = jdbcTemplate.query(
                """
                SELECT id FROM booking
                WHERE state = 'PENDING_CHECKIN' AND check_in_deadline <= ?
                ORDER BY check_in_deadline, id LIMIT ?
                """,
                (resultSet, rowNumber) -> resultSet.getLong(1),
                timestamp,
                batchSize);
        int released = 0;
        for (Long bookingId : pending) {
            BookingRecord booking = getBookingForUpdate(bookingId);
            if (booking.state() == BookingState.PENDING_CHECKIN
                    && !booking.checkInDeadline().isAfter(timestamp)) {
                settle(booking, SettleReason.NO_SHOW, "worker");
                released++;
            }
        }

        int remaining = batchSize - released;
        if (remaining > 0) {
            List<Long> away = jdbcTemplate.query(
                    """
                    SELECT id FROM booking
                    WHERE state = 'AWAY' AND away_started_at IS NOT NULL
                    ORDER BY away_started_at, id LIMIT ?
                    """,
                    (resultSet, rowNumber) -> resultSet.getLong(1),
                    remaining);
            for (Long bookingId : away) {
                BookingRecord booking = getBookingForUpdate(bookingId);
                Policy policy = policyForVersion(booking.policyVersion());
                LocalDateTime awayStartedAt = jdbcTemplate.queryForObject(
                        "SELECT away_started_at FROM booking WHERE id = ?",
                        LocalDateTime.class,
                        bookingId);
                if (booking.state() == BookingState.AWAY) {
                    if (!booking.slotEnd().isAfter(timestamp)) {
                        settle(booking, SettleReason.SESSION_END, "worker");
                        released++;
                    } else if (!awayStartedAt.plusMinutes(policy.awayTimeoutMinutes()).isAfter(timestamp)) {
                        settle(booking, SettleReason.AWAY_TIMEOUT, "worker");
                        released++;
                    }
                }
            }
        }

        int stillRemaining = batchSize - released;
        if (stillRemaining > 0) {
            List<Long> ended = jdbcTemplate.query(
                    """
                    SELECT id FROM booking
                    WHERE state = 'IN_USE' AND slot_end <= ?
                    ORDER BY slot_end, id LIMIT ?
                    """,
                    (resultSet, rowNumber) -> resultSet.getLong(1),
                    timestamp,
                    stillRemaining);
            for (Long bookingId : ended) {
                BookingRecord booking = getBookingForUpdate(bookingId);
                if (booking.state() == BookingState.IN_USE && !booking.slotEnd().isAfter(timestamp)) {
                    settle(booking, SettleReason.SESSION_END, "worker");
                    released++;
                }
            }
        }
        return released;
    }

    private BookingRecord transition(
            long bookingId,
            String userId,
            String idempotencyKey,
            String operation,
            BookingTransition action) {
        requireIdempotencyKey(idempotencyKey);
        IdempotencyService.Replay replay = idempotencyService.findClientKey(idempotencyKey).orElse(null);
        if (replay != null) {
            requireReplayOperation(replay, operation);
            BookingRecord replayedBooking = getBooking(Long.parseLong(replay.resultRef()));
            if (!replayedBooking.userId().equals(userId)) {
                throw new BookingEngineException("FORBIDDEN", "Idempotency key belongs to another user");
            }
            return replayedBooking;
        }
        BookingRecord booking = getBookingForUpdate(bookingId);
        if (!booking.userId().equals(userId)) {
            throw new BookingEngineException("FORBIDDEN", "Booking belongs to another user");
        }
        action.apply(booking);
        insertIdempotency(
                idempotencyKey,
                Long.toString(bookingId),
                operation,
                Integer.toString(booking.policyVersion()),
                bookingId);
        return getBooking(bookingId);
    }

    private void updateBookingState(
            BookingRecord booking,
            BookingState next,
            SettleReason reason,
            String actor) {
        int updated = jdbcTemplate.update(
                """
                UPDATE booking SET state = ?, settle_reason = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND state = ?
                """,
                next.name(),
                reason == null ? null : reason.name(),
                booking.id(),
                booking.state().name());
        if (updated != 1) {
            throw stateConflict(booking);
        }
        insertEvent(booking.id(), "STATE_" + next.name(), actor);
        if (next == BookingState.FINISHED || next == BookingState.CANCELLED || next == BookingState.NO_SHOW) {
            eventPublisher.publishEvent(new SeatReleasedEvent(
                    booking.zoneId(),
                    booking.seatId(),
                    booking.slotStart(),
                    booking.slotEnd()));
        }
    }

    private void settle(BookingRecord booking, SettleReason reason, String actor) {
        BookingState next = BookingStateMachine.settle(booking.state(), reason);
        updateBookingState(booking, next, reason, actor);
        Policy policy = policyForVersion(booking.policyVersion());
        String ruleCode = ruleCode(reason);
        CreditRule rule = ruleCode == null
                ? null
                : CreditRules.resolveOne(ruleCode, policy.creditRuleDeltas());
        int delta = rule == null ? 0 : rule.delta();
        if (delta != 0) {
            String key = booking.id() + ":" + reason.name() + ":" + booking.policyVersion();
            creditLedgerService.append(new CreditLedgerService.AppendCommand(
                    booking.userId(),
                    reason.name(),
                    ruleCode,
                    Long.toString(booking.id()),
                    booking.policyVersion(),
                    delta,
                    rule.description(),
                    key));
        }
        insertEvent(booking.id(), "SETTLED_" + reason.name(), actor);
    }

    private static String ruleCode(SettleReason reason) {
        return switch (reason) {
            case NO_SHOW -> "R_NO_SHOW";
            case AWAY_TIMEOUT -> "R_AWAY_TIMEOUT";
            case CHECK_OUT -> "R_CHECK_OUT";
            case SESSION_END -> "R_SESSION_END";
            case USER_CANCEL -> "R_USER_CANCEL";
            case FORCED_RELEASE -> null;
        };
    }

    private void insertEvent(long bookingId, String event, String actor) {
        jdbcTemplate.update(
                "INSERT INTO booking_event (booking_id, event, actor) VALUES (?, ?, ?)",
                bookingId,
                event,
                actor);
    }

    private void insertIdempotency(
            String clientKey,
            String businessKey,
            String operation,
            String version,
            long bookingId) {
        idempotencyService.recordClientKey(
                clientKey,
                businessKey,
                operation,
                version,
                Long.toString(bookingId));
    }

    private long insertBooking(String sql, Object... args) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            java.sql.PreparedStatement statement =
                    connection.prepareStatement(sql, new String[] {"id"});
            for (int index = 0; index < args.length; index++) {
                statement.setObject(index + 1, args[index]);
            }
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Database did not return the new booking ID");
        }
        return key.longValue();
    }

    private boolean hasActiveBookingForUpdate(String userId) {
        return !jdbcTemplate.query(
                "SELECT id FROM booking WHERE user_id = ? AND state IN (" + ACTIVE_STATES + ") LIMIT 1 FOR UPDATE",
                (row, rowNumber) -> row.getLong(1),
                userId).isEmpty();
    }

    private boolean hasOverlappingBookingForUpdate(long seatId, LocalDateTime start, LocalDateTime end) {
        return !jdbcTemplate.query(
                ("""
                SELECT id FROM booking
                WHERE seat_id = ? AND state IN (%s) AND slot_start < ? AND slot_end > ?
                LIMIT 1 FOR UPDATE
                """).formatted(ACTIVE_STATES),
                (row, rowNumber) -> row.getLong(1),
                seatId,
                end,
                start).isEmpty();
    }

    private static void requireReplayOperation(IdempotencyService.Replay replay, String expectedOperation) {
        if (!expectedOperation.equals(replay.operation())) {
            throw new BookingEngineException(
                    "VALIDATION_FAILED",
                    "Idempotency-Key has already been used for a different operation");
        }
    }

    BookingRecord getBooking(long bookingId) {
        return jdbcTemplate.queryForObject(bookingQuery() + " WHERE b.id = ?", BOOKING_MAPPER, bookingId);
    }

    private BookingRecord getBookingForUpdate(long bookingId) {
        return jdbcTemplate.queryForObject(
                bookingQuery() + " WHERE b.id = ? FOR UPDATE",
                BOOKING_MAPPER,
                bookingId);
    }

    private static String bookingQuery() {
        return """
                SELECT b.id, b.user_id, b.seat_id, s.zone_id, z.name AS zone_name, s.label AS seat_label,
                       b.slot_start, b.slot_end, b.state, b.settle_reason, b.policy_version,
                       b.grace_period_minutes, b.check_in_deadline, b.created_at
                FROM booking b JOIN seat s ON s.id = b.seat_id
                JOIN zone z ON z.id = s.zone_id
                """;
    }

    private Seat lockSeat(long seatId) {
        List<Seat> seats = jdbcTemplate.query(
                "SELECT zone_id, label, status FROM seat WHERE id = ? FOR UPDATE",
                (resultSet, rowNumber) ->
                        new Seat(resultSet.getString(1), resultSet.getString(2), resultSet.getString(3)),
                seatId);
        if (seats.isEmpty()) {
            throw new BookingEngineException("NOT_FOUND", "Seat does not exist");
        }
        return seats.get(0);
    }

    private void lockZone(String zoneId) {
        List<String> zones = jdbcTemplate.query(
                "SELECT id FROM zone WHERE id = ? FOR UPDATE",
                (resultSet, rowNumber) -> resultSet.getString(1),
                zoneId);
        if (zones.isEmpty()) {
            throw new BookingEngineException("NOT_FOUND", "Zone does not exist");
        }
    }

    private boolean hasOverlappingBooking(long seatId, LocalDateTime start, LocalDateTime end) {
        return hasOverlappingBookingForUpdate(seatId, start, end);
    }

    private List<SeatAlternative> availableAlternatives(
            String zoneId,
            LocalDateTime start,
            LocalDateTime end,
            long unavailableSeatId) {
        return jdbcTemplate.query(
                ("""
                SELECT s.id, s.label, z.id AS zone_id, z.name AS zone_name
                FROM seat s JOIN zone z ON z.id = s.zone_id
                WHERE s.zone_id = ? AND s.status = 'ACTIVE' AND s.id <> ?
                  AND NOT EXISTS (
                      SELECT 1 FROM booking b
                      WHERE b.seat_id = s.id AND b.state IN (%s)
                        AND b.slot_start < ? AND b.slot_end > ?
                  )
                ORDER BY s.label LIMIT 3
                """).formatted(ACTIVE_STATES),
                (resultSet, rowNumber) -> new SeatAlternative(
                        PublicIds.seat(resultSet.getLong("id")),
                        resultSet.getString("label"),
                        new ZoneReference(
                                resultSet.getString("zone_id"),
                                resultSet.getString("zone_name"))),
                zoneId,
                unavailableSeatId,
                end,
                start);
    }

    private boolean quotaFull(String zoneId, LocalDateTime start, LocalDateTime end, Policy policy) {
        Integer capacity = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM seat WHERE zone_id = ? AND status = 'ACTIVE'",
                Integer.class,
                zoneId);
        if (capacity == null || capacity == 0) {
            return true;
        }
        double oversellRatio = oversellEnabled ? policy.oversellRatioMax() : 0;
        int limit = (int) Math.floor(capacity * (1 + oversellRatio));
        Integer activeCount = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM booking b
                JOIN seat s ON s.id = b.seat_id
                WHERE s.zone_id = ? AND b.state IN ('PENDING_CHECKIN', 'IN_USE', 'AWAY')
                  AND b.slot_start < ? AND b.slot_end > ?
                """,
                Integer.class,
                zoneId,
                end,
                start);
        return activeCount != null && activeCount >= limit;
    }

    private List<Map<String, String>> suggestedSlots(
            String zoneId,
            OffsetDateTime requestedStart,
            int durationMinutes) {
        List<ZoneHours> hours = jdbcTemplate.query(
                "SELECT open_from, open_to FROM zone WHERE id = ?",
                (resultSet, rowNumber) -> new ZoneHours(
                        resultSet.getTime("open_from").toLocalTime(),
                        resultSet.getTime("open_to").toLocalTime()),
                zoneId);
        if (hours.isEmpty()) {
            return List.of();
        }
        LocalDateTime localDate = requestedStart.toLocalDate().atStartOfDay();
        LocalDateTime localEndOfDay = localDate.plusDays(1);
        ZoneHours zoneHours = hours.get(0);
        List<Map<String, String>> suggestions = new ArrayList<>();
        for (LocalDateTime candidate = localDate.with(zoneHours.openFrom());
                !candidate.plusMinutes(durationMinutes).toLocalTime().isAfter(zoneHours.openTo())
                        && candidate.plusMinutes(durationMinutes).isBefore(localEndOfDay.plusSeconds(1));
                candidate = candidate.plusMinutes(30)) {
            if (candidate.equals(requestedStart.toLocalDateTime())) {
                continue;
            }
            LocalDateTime candidateUtc = candidate.atOffset(requestedStart.getOffset())
                    .withOffsetSameInstant(ZoneOffset.UTC)
                    .toLocalDateTime();
            LocalDateTime candidateEnd = candidateUtc.plusMinutes(durationMinutes);
            if (zoneHasAvailableSeat(zoneId, candidateUtc, candidateEnd)) {
                suggestions.add(Map.of(
                        "start", Times.utc(candidateUtc),
                        "end", Times.utc(candidateEnd)));
                if (suggestions.size() == 3) {
                    break;
                }
            }
        }
        return List.copyOf(suggestions);
    }

    private boolean zoneHasAvailableSeat(String zoneId, LocalDateTime start, LocalDateTime end) {
        List<Long> seatIds = jdbcTemplate.query(
                "SELECT id FROM seat WHERE zone_id = ? AND status = 'ACTIVE' ORDER BY label",
                (resultSet, rowNumber) -> resultSet.getLong(1),
                zoneId);
        return seatIds.stream().anyMatch(seatId -> !hasOverlappingBooking(seatId, start, end));
    }

    private static BookingEngineException ruleViolation(String code, String message) {
        return new BookingEngineException(
                "RULE_VIOLATION",
                message,
                Map.of("violations", List.of(Map.of("code", code, "message", message))));
    }

    boolean hasActiveBooking(String userId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM booking WHERE user_id = ? AND state IN (" + ACTIVE_STATES + ")",
                Integer.class,
                userId);
        return count != null && count > 0;
    }

    boolean seatAvailable(long seatId, LocalDateTime start, LocalDateTime end) {
        List<Long> activeSeats = jdbcTemplate.query(
                "SELECT id FROM seat WHERE id = ? AND status = 'ACTIVE'",
                (resultSet, rowNumber) -> resultSet.getLong(1),
                seatId);
        return !activeSeats.isEmpty() && !hasOverlappingBooking(seatId, start, end);
    }

    int creditScore(String userId) {
        return creditService.account(userId).score();
    }

    int dailyMinutes(String userId, LocalDateTime requestedStart) {
        LocalDate date = requestedStart.toLocalDate();
        LocalDateTime from = date.atStartOfDay();
        LocalDateTime to = from.plusDays(1);
        List<Slot> slots = jdbcTemplate.query(
                """
                SELECT slot_start, slot_end FROM booking
                WHERE user_id = ? AND state IN ('PENDING_CHECKIN', 'IN_USE', 'AWAY', 'FINISHED')
                  AND slot_start < ? AND slot_end > ?
                """,
                (resultSet, rowNumber) -> new Slot(
                        resultSet.getTimestamp(1).toLocalDateTime(),
                        resultSet.getTimestamp(2).toLocalDateTime()),
                userId,
                to,
                from);
        int total = 0;
        for (Slot slot : slots) {
            LocalDateTime overlapStart = slot.start().isAfter(from) ? slot.start() : from;
            LocalDateTime overlapEnd = slot.end().isBefore(to) ? slot.end() : to;
            total += Math.toIntExact(java.time.Duration.between(overlapStart, overlapEnd).toMinutes());
        }
        return total;
    }

    public PageResponse<BookingRecord> listForUser(String userId, int requestedPage, int requestedSize) {
        int size = Math.min(Math.max(requestedSize, 1), 100);
        int page = Math.max(requestedPage, 0);
        List<BookingRecord> items = jdbcTemplate.query(
                bookingQuery() + " WHERE b.user_id = ? ORDER BY b.created_at DESC, b.id DESC LIMIT ? OFFSET ?",
                BOOKING_MAPPER,
                userId,
                size,
                (long) page * size);
        Long total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM booking WHERE user_id = ?",
                Long.class,
                userId);
        return new PageResponse<>(items, page, size, total == null ? 0 : total);
    }

    public BookingRecord getForUser(long bookingId, String userId) {
        BookingRecord booking = getBooking(bookingId);
        if (!booking.userId().equals(userId)) {
            throw new BookingEngineException("FORBIDDEN", "Booking belongs to another user");
        }
        return booking;
    }

    public List<ZoneSummary> listZones(LocalDate date) {
        ZoneId zone = ZoneId.of("Asia/Shanghai");
        LocalDate targetDate = date == null ? LocalDate.now(zone) : date;
        LocalDateTime reference = targetDate.atTime(LocalTime.now(zone))
                .atZone(zone)
                .withZoneSameInstant(ZoneOffset.UTC)
                .toLocalDateTime();
        return jdbcTemplate.query(
                """
                SELECT z.id, z.name, z.open_from, z.open_to,
                       COUNT(CASE WHEN s.status = 'ACTIVE' THEN 1 END) AS seat_total,
                       SUM(CASE WHEN s.status = 'ACTIVE' AND NOT EXISTS (
                           SELECT 1 FROM booking b
                           WHERE b.seat_id = s.id AND b.state IN ('PENDING_CHECKIN', 'IN_USE', 'AWAY')
                             AND b.slot_start <= ? AND b.slot_end > ?
                       ) THEN 1 ELSE 0 END) AS seat_available
                FROM zone z
                LEFT JOIN seat s ON s.zone_id = z.id
                GROUP BY z.id, z.name, z.open_from, z.open_to
                ORDER BY z.id
                """,
                (resultSet, rowNumber) -> new ZoneSummary(
                        resultSet.getString("id"),
                        resultSet.getString("name"),
                        resultSet.getTime("open_from").toLocalTime().format(DateTimeFormatter.ofPattern("HH:mm")),
                        resultSet.getTime("open_to").toLocalTime().format(DateTimeFormatter.ofPattern("HH:mm")),
                        resultSet.getInt("seat_total"),
                        resultSet.getInt("seat_available")),
                reference,
                reference);
    }

    public SeatMap seatMap(String zoneId, OffsetDateTime requestedStart, int durationMinutes) {
        LocalDateTime start = requestedStart.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        if (durationMinutes < 30 || durationMinutes % 30 != 0
                || start.getMinute() % 30 != 0 || start.getSecond() != 0 || start.getNano() != 0) {
            throw new BookingEngineException("VALIDATION_FAILED", "Booking slots must align to 30 minutes");
        }
        LocalDateTime end = start.plusMinutes(durationMinutes);
        List<ZoneReference> zones = jdbcTemplate.query(
                "SELECT id, name FROM zone WHERE id = ?",
                (resultSet, rowNumber) -> new ZoneReference(
                        resultSet.getString("id"),
                        resultSet.getString("name")),
                zoneId);
        if (zones.isEmpty()) {
            throw new BookingEngineException("NOT_FOUND", "Zone does not exist");
        }
        List<SeatMapItem> seats = jdbcTemplate.query(
                """
                SELECT s.id, s.label,
                       CASE
                           WHEN s.status <> 'ACTIVE' THEN 'CLOSED'
                           WHEN EXISTS (
                               SELECT 1 FROM booking b
                               WHERE b.seat_id = s.id AND b.state IN ('PENDING_CHECKIN', 'IN_USE', 'AWAY')
                                 AND b.slot_start < ? AND b.slot_end > ?
                           ) THEN 'BOOKED'
                           ELSE 'AVAILABLE'
                       END AS seat_status
                FROM seat s
                WHERE s.zone_id = ?
                ORDER BY s.label
                """,
                (resultSet, rowNumber) -> new SeatMapItem(
                        PublicIds.seat(resultSet.getLong("id")),
                        resultSet.getString("label"),
                        resultSet.getString("seat_status")),
                end,
                start,
                zoneId);
        Policy policy = currentPolicy();
        double quota = 1 + (oversellEnabled ? policy.oversellRatioMax() : 0);
        return new SeatMap(zones.get(0), Times.utc(start), Times.utc(end), quota, seats);
    }

    Policy currentPolicy() {
        return toBookingPolicy(policyService.bookingPolicy());
    }

    private Policy policyForVersion(int version) {
        return toBookingPolicy(policyService.bookingPolicy(version));
    }

    private static Policy toBookingPolicy(PolicyService.BookingPolicy policy) {
        return new Policy(
                policy.version(),
                policy.gracePeriodMinutes(),
                policy.awayTimeoutMinutes(),
                policy.singleBookingMinutes(),
                policy.dailyBookingMinutes(),
                policy.creditThreshold(),
                policy.oversellRatioMax(),
                policy.waitlistCapacity(),
                policy.waitlistConfirmTimeoutMinutes(),
                policy.creditRuleDeltas(),
                policy.creditPriorityTiers().stream()
                        .map(tier -> new CreditTier(tier.minimumScore(), tier.advanceBookingHours()))
                        .toList());
    }

    private static BookingEngineException stateConflict(BookingRecord booking) {
        return new BookingEngineException(
                "BOOKING_STATE_CONFLICT",
                "Booking cannot transition from " + booking.state(),
                Map.of("current_state", booking.state().name()));
    }

    private static void requireIdempotencyKey(String key) {
        try {
            UUID.fromString(key);
        } catch (IllegalArgumentException | NullPointerException exception) {
            throw new BookingEngineException("VALIDATION_FAILED", "Idempotency-Key must be a UUID");
        }
    }

    private static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    record Policy(
            int version,
            int gracePeriodMinutes,
            int awayTimeoutMinutes,
            int singleBookingMinutes,
            int dailyBookingMinutes,
            int creditThreshold,
            double oversellRatioMax,
            int waitlistCapacity,
            int waitlistConfirmTimeoutMinutes,
            Map<String, Integer> creditRuleDeltas,
            List<CreditTier> creditPriorityTiers) {
    }

    record CreditTier(int minimumScore, int advanceBookingHours) {
    }

    private record Seat(String zoneId, String label, String status) {
    }

    private record ZoneHours(LocalTime openFrom, LocalTime openTo) {
    }

    private record Slot(LocalDateTime start, LocalDateTime end) {
    }

    public record ZoneReference(String id, String name) {
    }

    public record ZoneSummary(
            String id,
            String name,
            String openFrom,
            String openTo,
            int seatTotal,
            int seatAvailable) {
    }

    public record SeatMap(
            ZoneReference zone,
            String slotStart,
            String slotEnd,
            double quota,
            List<SeatMapItem> seats) {
    }

    public record SeatMapItem(String id, String label, String status) {
    }

    public record SeatAlternative(String id, String label, ZoneReference zone) {
    }

    @FunctionalInterface
    private interface BookingTransition {
        void apply(BookingRecord booking);
    }

    public record BookingRecord(
            long id,
            String userId,
            long seatId,
            String zoneId,
            String zoneName,
            String seatLabel,
            LocalDateTime slotStart,
            LocalDateTime slotEnd,
            BookingState state,
            SettleReason settleReason,
            int policyVersion,
            int gracePeriodMinutes,
            LocalDateTime checkInDeadline,
            LocalDateTime createdAt) {
    }
}
