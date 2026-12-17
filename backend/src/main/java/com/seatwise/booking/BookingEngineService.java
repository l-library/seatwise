package com.seatwise.booking;

import com.seatwise.audit.AuditWriter;
import com.seatwise.common.PageResponse;
import com.seatwise.common.PublicIds;
import com.seatwise.common.Times;
import com.seatwise.common.IdempotencyService;
import com.seatwise.credit.BookingCreditEntry;
import com.seatwise.credit.CreditLedgerService;
import com.seatwise.credit.CreditRule;
import com.seatwise.credit.CreditRules;
import com.seatwise.credit.CreditService;
import com.seatwise.device.DeviceQrTokenService;
import com.seatwise.ops.FeatureFlagService;
import com.seatwise.policy.PolicyService;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.time.format.DateTimeFormatter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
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
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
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
                    resultSet.getString("release_reason"),
                    resultSet.getInt("policy_version"),
                    resultSet.getInt("grace_period_minutes"),
                    resultSet.getTimestamp("check_in_deadline").toLocalDateTime(),
                    resultSet.getTimestamp("away_started_at") == null
                            ? null
                            : resultSet.getTimestamp("away_started_at").toLocalDateTime(),
                    resultSet.getTimestamp("created_at").toLocalDateTime());

    private final JdbcTemplate jdbcTemplate;
    private final SeatCodeVerifier seatCodeVerifier;
    private final DeviceQrTokenService deviceQrTokenService;
    private final ApplicationEventPublisher eventPublisher;
    private final IdempotencyService idempotencyService;
    private final CreditService creditService;
    private final CreditLedgerService creditLedgerService;
    private final PolicyService policyService;
    private final AuditWriter auditWriter;
    private final Clock clock;
    private final FeatureFlagService featureFlags;

    public BookingEngineService(
            JdbcTemplate jdbcTemplate,
            SeatCodeVerifier seatCodeVerifier,
            DeviceQrTokenService deviceQrTokenService,
            ApplicationEventPublisher eventPublisher,
            CreditService creditService,
            CreditLedgerService creditLedgerService,
            PolicyService policyService,
            AuditWriter auditWriter,
            IdempotencyService idempotencyService,
            ObjectProvider<Clock> clockProvider,
            FeatureFlagService featureFlags) {
        this.jdbcTemplate = jdbcTemplate;
        this.seatCodeVerifier = seatCodeVerifier;
        this.deviceQrTokenService = deviceQrTokenService;
        this.eventPublisher = eventPublisher;
        this.creditService = creditService;
        this.creditLedgerService = creditLedgerService;
        this.policyService = policyService;
        this.auditWriter = auditWriter;
        this.idempotencyService = idempotencyService;
        this.clock = clockProvider.getIfAvailable(Clock::systemUTC);
        this.featureFlags = featureFlags;
    }

    @Transactional
    public BookingRecord create(
            String userId,
            long seatId,
            OffsetDateTime requestedStart,
            int durationMinutes,
            String idempotencyKey) {
        return createWithReplay(userId, seatId, requestedStart, durationMinutes, idempotencyKey).booking();
    }

    @Transactional
    public BookingResult createWithReplay(
            String userId,
            long seatId,
            OffsetDateTime requestedStart,
            int durationMinutes,
            String idempotencyKey) {
        requireIdempotencyKey(idempotencyKey);
        if (requestedStart == null) {
            throw new BookingEngineException("VALIDATION_FAILED", "slot_start is required");
        }
        Instant now = clock.instant();
        LocalDateTime start = LocalDateTime.ofInstant(requestedStart.toInstant(), ZoneOffset.UTC);
        if (durationMinutes < 30 || durationMinutes % 30 != 0
                || start.getMinute() % 30 != 0 || start.getSecond() != 0 || start.getNano() != 0) {
            throw new BookingEngineException("VALIDATION_FAILED", "Booking slots must align to 30 minutes");
        }
        String businessKey = userId + ":" + seatId + ":" + start;

        IdempotencyService.Replay replay = idempotencyService.claimClientKey(
                idempotencyKey,
                userId,
                "CREATE",
                Long.toString(seatId),
                start.toInstant(ZoneOffset.UTC).toString(),
                Integer.toString(durationMinutes)).orElse(null);
        if (replay != null) {
            requireReplayOperation(replay, "CREATE");
            BookingRecord booking = replayBooking(replay);
            if (!booking.userId().equals(userId)) {
                throw new BookingEngineException("FORBIDDEN", "Idempotency key belongs to another user");
            }
            requireReplayBusinessKey(replay, businessKey);
            return new BookingResult(booking, replay);
        }

        Policy policy = currentPolicy();
        String version = Integer.toString(policy.version());
        IdempotencyService.Replay businessReplay =
                idempotencyService.claimBusinessResult(businessKey, "CREATE", version).orElse(null);
        if (businessReplay != null) {
            requireReplay(businessReplay, "CREATE", businessKey);
            BookingRecord booking = replayBooking(businessReplay);
            if (!booking.userId().equals(userId)) {
                throw new BookingEngineException("FORBIDDEN", "Idempotency key belongs to another user");
            }
            return new BookingResult(booking, businessReplay);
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
        if (!dailyAdmissionFits(userId, start, durationMinutes, policy.dailyBookingMinutes())) {
            throw ruleViolation("DAILY_LIMIT_EXCEEDED", "Daily booking duration exceeds policy");
        }

        Seat seat = lockSeat(seatId);
        if (!"ACTIVE".equals(seat.status())) {
            throw ruleViolation("SEAT_NOT_AVAILABLE", "Seat is not active");
        }
        ZoneHours hours = lockZone(seat.zoneId());
        requireValidSlot(hours, start, end, now);
        requireNotClosed(seat.zoneId(), start, end);
        if (quotaFull(seat.zoneId(), start, end, policy)) {
            throw new BookingEngineException(
                    "RULE_VIOLATION",
                    "Zone capacity is full for the requested slot",
                    Map.of(
                            "violations", List.of(Map.of(
                                    "code", "QUOTA_FULL",
                                    "message", "该区域此时段已达到预约配额")),
                            "suggested_slots",
                            suggestedSlots(
                                    userId,
                                    seat.zoneId(),
                                    requestedStart,
                                    durationMinutes,
                                    hours,
                                    now,
                                    policy)));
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
            IdempotencyService.Replay concurrentReplay =
                    idempotencyService.claimBusinessResult(businessKey, "CREATE", version).orElse(null);
            if (concurrentReplay != null) {
                return new BookingResult(
                        replayBooking(concurrentReplay), concurrentReplay);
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
                businessKey,
                "CREATE",
                version,
                bookingId);
        return new BookingResult(getBookingForUpdate(bookingId), null);
    }

    @Transactional
    public BookingRecord checkIn(long bookingId, String userId, String seatCode, String idempotencyKey) {
        return checkInWithReplay(bookingId, userId, seatCode, null, idempotencyKey).booking();
    }

    @Transactional
    public BookingResult checkInWithReplay(
            long bookingId,
            String userId,
            String seatCode,
            String idempotencyKey) {
        return checkInWithReplay(bookingId, userId, seatCode, null, idempotencyKey);
    }

    @Transactional
    public BookingResult checkInWithReplay(
            long bookingId,
            String userId,
            String seatCode,
            String qrToken,
            String idempotencyKey) {
        boolean hasSeatCode = seatCode != null && !seatCode.isBlank();
        boolean hasQrToken = qrToken != null && !qrToken.isBlank();
        if (hasSeatCode == hasQrToken) {
            throw new BookingEngineException(
                    "VALIDATION_FAILED",
                    hasSeatCode
                            ? "seat_code and qr_token cannot both be provided"
                            : "seat_code or qr_token is required");
        }
        String requestField = hasQrToken ? "qr_token:" + qrToken : seatCode;
        return transitionWithReplay(
                bookingId,
                userId,
                idempotencyKey,
                "CHECK_IN",
                booking -> {
                    if (booking.state() != BookingState.PENDING_CHECKIN) {
                        throw stateConflict(booking);
                    }
                    LocalDateTime now = utcNow();
                    if (now.isBefore(booking.slotStart())) {
                        throw new BookingEngineException("CHECK_IN_TOO_EARLY", "尚未到签到时间");
                    }
                    if (!now.isBefore(booking.checkInDeadline())) {
                        throw new BookingEngineException("BOOKING_STATE_CONFLICT", "Check-in deadline has passed");
                    }
                    if (hasQrToken) {
                        verifyQrToken(booking, qrToken, now);
                    } else if (!seatCodeVerifier.isValid(
                            seatCode,
                            booking.id(),
                            booking.seatId(),
                            now.toInstant(ZoneOffset.UTC))) {
                        throw new BookingEngineException("SEAT_CODE_INVALID", "Seat code is invalid or expired");
                    }
                    updateBookingState(booking, BookingStateMachine.transition(
                            booking.state(),
                            BookingAction.CHECK_IN), null, userId);
                },
                true,
                requestField);
    }

    private void verifyQrToken(BookingRecord booking, String qrToken, LocalDateTime now) {
        DeviceQrTokenService.Verification verification = deviceQrTokenService.verify(
                qrToken, booking.zoneId(), now.toInstant(ZoneOffset.UTC));
        switch (verification) {
            case VALID -> {
                return;
            }
            case EXPIRED -> throw new BookingEngineException(
                    "QR_TOKEN_EXPIRED", "签到二维码已过期，请重新扫码");
            case ZONE_MISMATCH -> throw new BookingEngineException(
                    "QR_TOKEN_ZONE_MISMATCH", "签到二维码不属于该预约区域");
            case INVALID -> throw new BookingEngineException(
                    "QR_TOKEN_INVALID", "签到二维码无效");
            default -> throw new BookingEngineException("QR_TOKEN_INVALID", "签到二维码无效");
        }
    }

    @Transactional
    public BookingRecord startAway(long bookingId, String userId, String idempotencyKey) {
        return startAwayWithReplay(bookingId, userId, idempotencyKey).booking();
    }

    @Transactional
    public BookingResult startAwayWithReplay(long bookingId, String userId, String idempotencyKey) {
        return transitionWithReplay(bookingId, userId, idempotencyKey, "AWAY", booking -> {
            BookingState next = BookingStateMachine.transition(booking.state(), BookingAction.START_AWAY);
            updateBookingState(booking, next, null, userId);
            jdbcTemplate.update("UPDATE booking SET away_started_at = ? WHERE id = ?", utcNow(), bookingId);
        });
    }

    @Transactional
    public BookingRecord returnFromAway(long bookingId, String userId, String idempotencyKey) {
        return returnFromAwayWithReplay(bookingId, userId, idempotencyKey).booking();
    }

    @Transactional
    public BookingResult returnFromAwayWithReplay(long bookingId, String userId, String idempotencyKey) {
        return transitionWithReplay(bookingId, userId, idempotencyKey, "RETURN", booking -> {
            if (booking.state() != BookingState.AWAY) {
                throw stateConflict(booking);
            }
            Policy policy = policyForVersion(booking.policyVersion());
            LocalDateTime awayStartedAt = booking.awayStartedAt();
            if (awayStartedAt == null) {
                throw new BookingEngineException("BOOKING_STATE_CONFLICT", "Away start time is missing");
            }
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
        return releaseWithReplay(bookingId, userId, idempotencyKey).booking();
    }

    @Transactional
    public BookingResult releaseWithReplay(long bookingId, String userId, String idempotencyKey) {
        return transitionWithReplay(bookingId, userId, idempotencyKey, SettleReason.CHECK_OUT.name(), booking -> {
            if (booking.state() != BookingState.IN_USE && booking.state() != BookingState.AWAY) {
                throw stateConflict(booking);
            }
            settle(booking, SettleReason.CHECK_OUT, userId);
        });
    }

    @Transactional
    public BookingRecord cancel(long bookingId, String userId, String idempotencyKey) {
        return cancelWithReplay(bookingId, userId, idempotencyKey).booking();
    }

    @Transactional
    public BookingResult cancelWithReplay(long bookingId, String userId, String idempotencyKey) {
        return transitionWithReplay(bookingId, userId, idempotencyKey, SettleReason.USER_CANCEL.name(), booking -> {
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
        return forceReleaseWithReplay(bookingId, operatorId, reason, idempotencyKey).booking();
    }

    @Transactional
    public BookingResult forceReleaseWithReplay(
            long bookingId,
            String operatorId,
            String reason,
            String idempotencyKey) {
        if (reason == null || reason.isBlank()) {
            throw new BookingEngineException("VALIDATION_FAILED", "强制释放理由不能为空");
        }
        if (reason.length() > 500) {
            throw new BookingEngineException("VALIDATION_FAILED", "强制释放理由不能超过500个字符");
        }
        return transitionWithReplay(
                bookingId,
                operatorId,
                idempotencyKey,
                SettleReason.FORCED_RELEASE.name(),
                booking -> {
                    if (!BookingStateMachine.canSettle(booking.state(), SettleReason.FORCED_RELEASE)) {
                        throw stateConflict(booking);
                    }
                    settle(booking, SettleReason.FORCED_RELEASE, operatorId, reason);
                    auditWriter.record(
                            operatorId,
                            "FORCE_RELEASE_BOOKING",
                            "BOOKING",
                            Long.toString(bookingId),
                            reason,
                            Map.of("previous_state", booking.state().name()));
                },
                // The admin endpoint has already enforced the ADMIN role; force release is the only
                // transition an admin may apply to another user's booking.
                false,
                reason,
                "true");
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
        return transitionWithReplay(bookingId, userId, idempotencyKey, operation, action).booking();
    }

    private BookingResult transitionWithReplay(
            long bookingId,
            String userId,
            String idempotencyKey,
            String operation,
            BookingTransition action) {
        return transitionWithReplay(
                bookingId, userId, idempotencyKey, operation, action, true);
    }

    private BookingResult transitionWithReplay(
            long bookingId,
            String userId,
            String idempotencyKey,
            String operation,
            BookingTransition action,
            boolean requireBookingOwner,
            String... requestFields) {
        requireIdempotencyKey(idempotencyKey);
        String businessKey = Long.toString(bookingId);
        IdempotencyService.Replay replay = idempotencyService.claimClientKey(
                idempotencyKey,
                userId,
                operation,
                businessKey,
                requestFields).orElse(null);
        if (replay != null) {
            requireReplayOperation(replay, operation);
            BookingRecord replayedBooking = replayBooking(replay);
            if (requireBookingOwner && !replayedBooking.userId().equals(userId)) {
                throw new BookingEngineException("FORBIDDEN", "Idempotency key belongs to another user");
            }
            requireReplayBusinessKey(replay, businessKey);
            return new BookingResult(replayedBooking, replay);
        }
        BookingRecord booking = getBookingForUpdate(bookingId);
        if (requireBookingOwner && !booking.userId().equals(userId)) {
            throw new BookingEngineException("FORBIDDEN", "Booking belongs to another user");
        }
        BookingState replayTarget = replayTarget(operation);
        BookingState sourceState = sourceState(operation);
        if (sourceState != null && booking.state() != sourceState && booking.state() != replayTarget) {
            throw stateConflict(booking);
        }
        String version = transitionVersion(booking, operation);
        IdempotencyService.Replay businessReplay = idempotencyService.claimBusinessResult(
                businessKey, operation, version).orElse(null);
        if (businessReplay != null) {
            if (requireBookingOwner && !booking.userId().equals(userId)) {
                throw new BookingEngineException("FORBIDDEN", "Idempotency key belongs to another user");
            }
            if (replayTarget != null && booking.state() != replayTarget) {
                throw stateConflict(booking);
            }
            return new BookingResult(booking, businessReplay);
        }
        action.apply(booking);
        insertIdempotency(
                idempotencyKey,
                businessKey,
                operation,
                version,
                bookingId);
        return new BookingResult(getBookingForUpdate(bookingId), null);
    }

    /**
     * AWAY and RETURN repeat within one booking, so policy version alone cannot identify the cycle.
     * The current read of the preceding state event gives each cycle its own business version and
     * defeats a repeatable-read snapshot taken before the booking row lock was acquired.
     */
    private String transitionVersion(BookingRecord booking, String operation) {
        String anchorEvent = switch (operation) {
            case "AWAY" -> "STATE_IN_USE";
            case "RETURN" -> "STATE_AWAY";
            default -> null;
        };
        if (anchorEvent == null) {
            return Integer.toString(booking.policyVersion());
        }
        return booking.policyVersion() + ":" + latestEventId(booking.id(), anchorEvent);
    }

    private static BookingState sourceState(String operation) {
        return switch (operation) {
            case "AWAY" -> BookingState.IN_USE;
            case "RETURN" -> BookingState.AWAY;
            default -> null;
        };
    }

    private static BookingState replayTarget(String operation) {
        return switch (operation) {
            case "AWAY" -> BookingState.AWAY;
            case "RETURN" -> BookingState.IN_USE;
            default -> null;
        };
    }

    private long latestEventId(long bookingId, String event) {
        List<Long> ids = jdbcTemplate.query(
                """
                SELECT id FROM booking_event
                WHERE booking_id = ? AND event = ?
                ORDER BY id DESC LIMIT 1 FOR UPDATE
                """,
                (resultSet, rowNumber) -> resultSet.getLong(1),
                bookingId,
                event);
        if (ids.isEmpty()) {
            throw new BookingEngineException(
                    "BOOKING_STATE_CONFLICT",
                    "Booking is not in a state that can " + ("AWAY".equals(event) ? "start away" : "return"));
        }
        return ids.get(0);
    }

    private void updateBookingState(
            BookingRecord booking,
            BookingState next,
            SettleReason reason,
            String actor) {
        updateBookingState(booking, next, reason, actor, null);
    }

    private void updateBookingState(
            BookingRecord booking,
            BookingState next,
            SettleReason reason,
            String actor,
            String releaseReason) {
        int updated = jdbcTemplate.update(
                """
                UPDATE booking SET state = ?, settle_reason = ?, release_reason = ?,
                                   updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND state = ?
                """,
                next.name(),
                reason == null ? null : reason.name(),
                releaseReason,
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
        settle(booking, reason, actor, null);
    }

    private void settle(
            BookingRecord booking,
            SettleReason reason,
            String actor,
            String releaseReason) {
        BookingState next = BookingStateMachine.settle(booking.state(), reason);
        updateBookingState(booking, next, reason, actor, releaseReason);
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

    private static void requireReplay(
            IdempotencyService.Replay replay,
            String expectedOperation,
            String expectedBusinessKey) {
        requireReplayOperation(replay, expectedOperation);
        requireReplayBusinessKey(replay, expectedBusinessKey);
    }

    // Check the operation before parsing result_ref: a key first used by another operation may not
    // hold a booking id at all, and must be rejected rather than fail with a parse error.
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

    private BookingRecord replayBooking(IdempotencyService.Replay replay) {
        String resultRef = replay.resultRef();
        if (resultRef == null || !resultRef.matches("[0-9]+")) {
            throw new BookingEngineException(
                    "IDEMPOTENCY_RESULT_UNAVAILABLE",
                    "历史幂等记录缺少可用的首次结果引用");
        }
        try {
            return getBookingForUpdate(Long.parseLong(resultRef));
        } catch (NumberFormatException exception) {
            throw new BookingEngineException(
                    "IDEMPOTENCY_RESULT_UNAVAILABLE",
                    "历史幂等记录缺少可用的首次结果引用");
        }
    }

    BookingRecord getBooking(long bookingId) {
        return jdbcTemplate.queryForObject(bookingQuery() + " WHERE b.id = ?", BOOKING_MAPPER, bookingId);
    }

    BookingRecord getBookingForUpdate(long bookingId) {
        return jdbcTemplate.queryForObject(
                bookingQuery() + " WHERE b.id = ? FOR UPDATE",
                BOOKING_MAPPER,
                bookingId);
    }

    private static String bookingQuery() {
        return """
                SELECT b.id, b.user_id, b.seat_id, s.zone_id, z.name AS zone_name, s.label AS seat_label,
                       b.slot_start, b.slot_end, b.state, b.settle_reason, b.release_reason,
                       b.policy_version,
                       b.grace_period_minutes, b.check_in_deadline, b.away_started_at, b.created_at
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

    private ZoneHours lockZone(String zoneId) {
        List<ZoneHours> zones = jdbcTemplate.query(
                "SELECT open_from, open_to, capacity, status FROM zone WHERE id = ? FOR UPDATE",
                (resultSet, rowNumber) -> new ZoneHours(
                        resultSet.getTime("open_from").toLocalTime(),
                        resultSet.getTime("open_to").toLocalTime(),
                        resultSet.getObject("capacity", Integer.class),
                        resultSet.getString("status")),
                zoneId);
        if (zones.isEmpty()) {
            throw new BookingEngineException("NOT_FOUND", "Zone does not exist");
        }
        return zones.get(0);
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
                SELECT s.id, s.label, z.id AS zone_id, z.name AS zone_name, z.status AS zone_status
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
                                resultSet.getString("zone_name"),
                                resultSet.getString("zone_status"))),
                zoneId,
                unavailableSeatId,
                end,
                start);
    }

    private boolean quotaFull(String zoneId, LocalDateTime start, LocalDateTime end, Policy policy) {
        Integer capacity = jdbcTemplate.queryForObject("""
                SELECT COALESCE(z.capacity, COUNT(CASE WHEN s.status = 'ACTIVE' THEN 1 END))
                FROM zone z LEFT JOIN seat s ON s.zone_id = z.id
                WHERE z.id = ?
                GROUP BY z.id, z.capacity
                """, Integer.class, zoneId);
        if (capacity == null || capacity == 0) {
            return true;
        }
        double oversellRatio = featureFlags.enabled("oversell") ? policy.oversellRatioMax() : 0;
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
            String userId,
            String zoneId,
            OffsetDateTime requestedStart,
            int durationMinutes,
            ZoneHours zoneHours,
            Instant now,
            Policy policy) {
        LocalDateTime requestedUtc =
                LocalDateTime.ofInstant(requestedStart.toInstant(), ZoneOffset.UTC);
        LocalDate businessDate = requestedStart.toInstant().atZone(BUSINESS_ZONE).toLocalDate();
        LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        List<Map<String, String>> suggestions = new ArrayList<>();
        for (LocalDateTime candidate = businessDate.atStartOfDay();
                candidate.isBefore(businessDate.plusDays(1).atStartOfDay());
                candidate = candidate.plusMinutes(30)) {
            LocalDateTime candidateUtc = LocalDateTime.ofInstant(
                    candidate.atZone(BUSINESS_ZONE).toInstant(), ZoneOffset.UTC);
            LocalDateTime candidateEnd = candidateUtc.plusMinutes(durationMinutes);
            if (candidateUtc.equals(requestedUtc) || candidateUtc.isBefore(nowUtc)) {
                continue;
            }
            if (!withinZoneHours(candidateUtc, candidateEnd, zoneHours)
                    || closureOverlaps(zoneId, candidateUtc, candidateEnd)
                    || quotaFull(zoneId, candidateUtc, candidateEnd, policy)
                    || !dailyAdmissionFits(
                            userId, candidateUtc, durationMinutes, policy.dailyBookingMinutes())
                    || !zoneHasAvailableSeat(zoneId, candidateUtc, candidateEnd)) {
                continue;
            }
            suggestions.add(Map.of(
                    "start", Times.utc(candidateUtc),
                    "end", Times.utc(candidateEnd)));
            if (suggestions.size() == 3) {
                break;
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

    void requireValidSlot(
            String zoneId,
            LocalDateTime startUtc,
            LocalDateTime endUtc,
            Instant now) {
        List<ZoneHours> hours = jdbcTemplate.query(
                "SELECT open_from, open_to, capacity, status FROM zone WHERE id = ?",
                (resultSet, rowNumber) -> new ZoneHours(
                        resultSet.getTime("open_from").toLocalTime(),
                        resultSet.getTime("open_to").toLocalTime(),
                        resultSet.getObject("capacity", Integer.class),
                        resultSet.getString("status")),
                zoneId);
        if (hours.isEmpty()) {
            throw new BookingEngineException("NOT_FOUND", "Zone does not exist");
        }
        requireValidSlot(hours.get(0), startUtc, endUtc, now);
        requireNotClosed(zoneId, startUtc, endUtc);
    }

    private void requireNotClosed(String zoneId, LocalDateTime startUtc, LocalDateTime endUtc) {
        if (closureOverlaps(zoneId, startUtc, endUtc)) {
            throw ruleViolation("ZONE_CLOSED", "Zone is temporarily closed for the requested slot");
        }
    }

    private boolean closureOverlaps(String zoneId, LocalDateTime startUtc, LocalDateTime endUtc) {
        Integer closures = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM zone_closure
                WHERE zone_id = ? AND from_at < ? AND to_at > ?
                """, Integer.class, zoneId, endUtc, startUtc);
        return closures != null && closures > 0;
    }

    private static void requireValidSlot(
            ZoneHours zoneHours,
            LocalDateTime startUtc,
            LocalDateTime endUtc,
            Instant now) {
        if (startUtc.isBefore(LocalDateTime.ofInstant(now, ZoneOffset.UTC))) {
            throw ruleViolation("SLOT_EXPIRED", "Requested slot has already started");
        }
        if (!"ACTIVE".equals(zoneHours.status())) {
            throw ruleViolation("ZONE_CLOSED", "Zone is closed for maintenance");
        }
        if (!withinZoneHours(startUtc, endUtc, zoneHours)) {
            throw ruleViolation("ZONE_CLOSED", "Requested slot is outside the zone opening hours");
        }
    }

    private static boolean withinZoneHours(
            LocalDateTime startUtc,
            LocalDateTime endUtc,
            ZoneHours zoneHours) {
        LocalDateTime startLocal = LocalDateTime.ofInstant(startUtc.toInstant(ZoneOffset.UTC), BUSINESS_ZONE);
        LocalDateTime endLocal = LocalDateTime.ofInstant(endUtc.toInstant(ZoneOffset.UTC), BUSINESS_ZONE);
        LocalDateTime open = startLocal.toLocalDate().atTime(zoneHours.openFrom());
        LocalDateTime close = startLocal.toLocalDate().atTime(zoneHours.openTo());
        return !startLocal.isBefore(open) && !endLocal.isAfter(close);
    }

    int dailyMinutes(String userId, LocalDateTime requestedStart) {
        LocalDate businessDate = LocalDateTime.ofInstant(
                        requestedStart.toInstant(ZoneOffset.UTC), BUSINESS_ZONE)
                .toLocalDate();
        return dailyMinutesOn(userId, businessDate);
    }

    private boolean dailyAdmissionFits(
            String userId, LocalDateTime startUtc, int durationMinutes, int dailyLimitMinutes) {
        LocalDateTime endUtc = startUtc.plusMinutes(durationMinutes);
        LocalDate firstDay = LocalDateTime.ofInstant(startUtc.toInstant(ZoneOffset.UTC), BUSINESS_ZONE)
                .toLocalDate();
        LocalDate lastDay = LocalDateTime.ofInstant(
                        endUtc.minusNanos(1).toInstant(ZoneOffset.UTC), BUSINESS_ZONE)
                .toLocalDate();
        for (LocalDate day = firstDay; !day.isAfter(lastDay); day = day.plusDays(1)) {
            LocalDateTime dayStartUtc = LocalDateTime.ofInstant(
                    day.atStartOfDay(BUSINESS_ZONE).toInstant(), ZoneOffset.UTC);
            LocalDateTime dayEndUtc = LocalDateTime.ofInstant(
                    day.plusDays(1).atStartOfDay(BUSINESS_ZONE).toInstant(), ZoneOffset.UTC);
            LocalDateTime overlapStart = startUtc.isAfter(dayStartUtc) ? startUtc : dayStartUtc;
            LocalDateTime overlapEnd = endUtc.isBefore(dayEndUtc) ? endUtc : dayEndUtc;
            int overlapMinutes = Math.toIntExact(
                    java.time.Duration.between(overlapStart, overlapEnd).toMinutes());
            if (dailyMinutesOn(userId, day) + overlapMinutes > dailyLimitMinutes) {
                return false;
            }
        }
        return true;
    }

    private int dailyMinutesOn(String userId, LocalDate businessDate) {
        LocalDateTime from = LocalDateTime.ofInstant(
                businessDate.atStartOfDay(BUSINESS_ZONE).toInstant(), ZoneOffset.UTC);
        LocalDateTime to = LocalDateTime.ofInstant(
                businessDate.plusDays(1).atStartOfDay(BUSINESS_ZONE).toInstant(), ZoneOffset.UTC);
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

    public Map<Long, List<BookingCreditEntry>> creditEntriesForBookings(
            String userId, Collection<Long> bookingIds) {
        return creditService.bookingCreditEntries(userId, bookingIds);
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
                SELECT z.id, z.name, z.open_from, z.open_to, z.capacity, z.status,
                       COUNT(CASE WHEN s.status = 'ACTIVE' THEN 1 END) AS seat_total,
                       SUM(CASE WHEN s.status = 'ACTIVE' AND NOT EXISTS (
                           SELECT 1 FROM booking b
                           WHERE b.seat_id = s.id AND b.state IN ('PENDING_CHECKIN', 'IN_USE', 'AWAY')
                             AND b.slot_start <= ? AND b.slot_end > ?
                       ) AND NOT EXISTS (
                           SELECT 1 FROM zone_closure c
                           WHERE c.zone_id = z.id AND c.from_at <= ? AND c.to_at > ?
                       ) THEN 1 ELSE 0 END) AS seat_available
                FROM zone z
                LEFT JOIN seat s ON s.zone_id = z.id
                GROUP BY z.id, z.name, z.open_from, z.open_to, z.capacity, z.status
                ORDER BY z.id
                """,
                (resultSet, rowNumber) -> new ZoneSummary(
                        resultSet.getString("id"),
                        resultSet.getString("name"),
                        resultSet.getTime("open_from").toLocalTime().format(DateTimeFormatter.ofPattern("HH:mm")),
                        resultSet.getTime("open_to").toLocalTime().format(DateTimeFormatter.ofPattern("HH:mm")),
                        resultSet.getInt("seat_total"),
                        resultSet.getInt("seat_available"),
                        resultSet.getObject("capacity", Integer.class),
                        resultSet.getString("status")),
                reference,
                reference,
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
                "SELECT id, name, status FROM zone WHERE id = ?",
                (resultSet, rowNumber) -> new ZoneReference(
                        resultSet.getString("id"),
                        resultSet.getString("name"),
                        resultSet.getString("status")),
                zoneId);
        if (zones.isEmpty()) {
            throw new BookingEngineException("NOT_FOUND", "Zone does not exist");
        }
        List<SeatMapItem> seats = jdbcTemplate.query(
                """
                SELECT s.id, s.label,
                       CASE
                           WHEN ? <> 'ACTIVE' OR s.status <> 'ACTIVE' THEN 'CLOSED'
                           WHEN EXISTS (
                               SELECT 1 FROM zone_closure c
                               WHERE c.zone_id = s.zone_id AND c.from_at < ? AND c.to_at > ?
                           ) THEN 'CLOSED'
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
                zones.get(0).status(),
                end,
                start,
                end,
                start,
                zoneId);
        Policy policy = currentPolicy();
        double quota = 1 + (featureFlags.enabled("oversell") ? policy.oversellRatioMax() : 0);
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

    private LocalDateTime utcNow() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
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

    private record ZoneHours(
            LocalTime openFrom, LocalTime openTo, Integer capacity, String status) {
    }

    private record Slot(LocalDateTime start, LocalDateTime end) {
    }

    public record BookingResult(BookingRecord booking, IdempotencyService.Replay replay) { }

    public record ZoneReference(String id, String name, String status) {
    }

    public record ZoneSummary(
            String id,
            String name,
            String openFrom,
            String openTo,
            int seatTotal,
            int seatAvailable,
            Integer capacity,
            String status) {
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
            String releaseReason,
            int policyVersion,
            int gracePeriodMinutes,
            LocalDateTime checkInDeadline,
            LocalDateTime awayStartedAt,
            LocalDateTime createdAt) {
    }
}
