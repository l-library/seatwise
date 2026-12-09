package com.seatwise.booking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
    private static final RowMapper<BookingRecord> BOOKING_MAPPER = (resultSet, rowNumber) ->
            new BookingRecord(
                    resultSet.getLong("id"),
                    resultSet.getString("user_id"),
                    resultSet.getLong("seat_id"),
                    resultSet.getString("zone_id"),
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
    private final ObjectMapper objectMapper;
    private final SeatCodeVerifier seatCodeVerifier;
    private final ApplicationEventPublisher eventPublisher;

    public BookingEngineService(
            JdbcTemplate jdbcTemplate,
            SeatCodeVerifier seatCodeVerifier,
            ApplicationEventPublisher eventPublisher) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = new ObjectMapper();
        this.seatCodeVerifier = seatCodeVerifier;
        this.eventPublisher = eventPublisher;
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

        Replay replay = findReplay(idempotencyKey);
        if (replay != null) {
            requireReplayOperation(replay, "CREATE");
            BookingRecord booking = getBooking(replay.bookingId());
            if (!booking.userId().equals(userId)) {
                throw new BookingEngineException("FORBIDDEN", "Idempotency key belongs to another user");
            }
            return booking;
        }

        Policy policy = currentPolicy();
        Long businessReplay = findBusinessReplay(
                userId + ":" + seatId + ":" + start,
                "CREATE",
                Integer.toString(policy.version()));
        if (businessReplay != null) {
            return getBooking(businessReplay);
        }
        if (durationMinutes > policy.singleBookingMinutes()) {
            throw new BookingEngineException("RULE_VIOLATION", "Single booking duration exceeds policy");
        }
        if (creditScore(userId) < policy.creditThreshold()) {
            throw new BookingEngineException("RULE_VIOLATION", "Credit score is below the booking threshold");
        }
        if (hasActiveBooking(userId)) {
            throw new BookingEngineException("RULE_VIOLATION", "User already has an active booking");
        }
        LocalDateTime end = start.plusMinutes(durationMinutes);
        if (dailyMinutes(userId, start) + durationMinutes > policy.dailyBookingMinutes()) {
            throw new BookingEngineException("RULE_VIOLATION", "Daily booking duration exceeds policy");
        }

        Seat seat = lockSeat(seatId);
        if (!"ACTIVE".equals(seat.status())) {
            throw new BookingEngineException("RULE_VIOLATION", "Seat is not active");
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
            Long concurrentReplay = findBusinessReplayForUpdate(
                    userId + ":" + seatId + ":" + start,
                    "CREATE",
                    Integer.toString(policy.version()));
            if (concurrentReplay != null) {
                return getBooking(concurrentReplay);
            }
            if (hasActiveBookingForUpdate(userId)) {
                throw new BookingEngineException("RULE_VIOLATION", "User already has an active booking");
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
        Replay replay = findReplay(idempotencyKey);
        if (replay != null) {
            requireReplayOperation(replay, operation);
            BookingRecord replayedBooking = getBooking(replay.bookingId());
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
        int delta = policy.creditDeltas().getOrDefault(reason.name(), 0);
        if (delta != 0) {
            String key = booking.id() + ":" + reason.name() + ":" + booking.policyVersion();
            jdbcTemplate.update(
                    """
                    INSERT INTO credit_ledger (user_id, reason, delta, idempotency_key)
                    VALUES (?, ?, ?, ?)
                    """,
                    booking.userId(),
                    reason.name(),
                    delta,
                    key);
        }
        insertEvent(booking.id(), "SETTLED_" + reason.name(), actor);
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
        jdbcTemplate.update(
                """
                INSERT INTO idempotency (client_key, business_key, op, version, result_ref)
                VALUES (?, ?, ?, ?, ?)
                """,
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

    private Replay findReplay(String clientKey) {
        List<Replay> result = jdbcTemplate.query(
                "SELECT op, result_ref FROM idempotency WHERE client_key = ?",
                (row, rowNumber) -> new Replay(row.getString("op"), Long.valueOf(row.getString("result_ref"))),
                clientKey);
        return result.isEmpty() ? null : result.get(0);
    }

    private Long findBusinessReplay(String businessKey, String operation, String version) {
        List<String> result = jdbcTemplate.query(
                """
                SELECT result_ref FROM idempotency
                WHERE business_key = ? AND op = ? AND version = ?
                """,
                (row, rowNumber) -> row.getString(1),
                businessKey,
                operation,
                version);
        return result.isEmpty() ? null : Long.valueOf(result.get(0));
    }

    private Long findBusinessReplayForUpdate(String businessKey, String operation, String version) {
        List<String> result = jdbcTemplate.query(
                """
                SELECT result_ref FROM idempotency
                WHERE business_key = ? AND op = ? AND version = ? FOR UPDATE
                """,
                (row, rowNumber) -> row.getString(1),
                businessKey,
                operation,
                version);
        return result.isEmpty() ? null : Long.valueOf(result.get(0));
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

    private static void requireReplayOperation(Replay replay, String expectedOperation) {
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
                SELECT b.id, b.user_id, b.seat_id, s.zone_id, s.label AS seat_label,
                       b.slot_start, b.slot_end, b.state, b.settle_reason, b.policy_version,
                       b.grace_period_minutes, b.check_in_deadline, b.created_at
                FROM booking b JOIN seat s ON s.id = b.seat_id
                """;
    }

    private Seat lockSeat(long seatId) {
        return jdbcTemplate.queryForObject(
                "SELECT zone_id, label, status FROM seat WHERE id = ? FOR UPDATE",
                (resultSet, rowNumber) ->
                        new Seat(resultSet.getString(1), resultSet.getString(2), resultSet.getString(3)),
                seatId);
    }

    private boolean hasOverlappingBooking(long seatId, LocalDateTime start, LocalDateTime end) {
        Integer count = jdbcTemplate.queryForObject(
                ("""
                SELECT COUNT(*) FROM booking
                WHERE seat_id = ? AND state IN (%s)
                  AND slot_start < ? AND slot_end > ?
                """).formatted(ACTIVE_STATES),
                Integer.class,
                seatId,
                end,
                start);
        return count != null && count > 0;
    }

    private List<Long> availableAlternatives(
            String zoneId,
            LocalDateTime start,
            LocalDateTime end,
            long unavailableSeatId) {
        return jdbcTemplate.query(
                ("""
                SELECT s.id FROM seat s
                WHERE s.zone_id = ? AND s.status = 'ACTIVE' AND s.id <> ?
                  AND NOT EXISTS (
                      SELECT 1 FROM booking b
                      WHERE b.seat_id = s.id AND b.state IN (%s)
                        AND b.slot_start < ? AND b.slot_end > ?
                  )
                ORDER BY s.label LIMIT 3
                """).formatted(ACTIVE_STATES),
                (resultSet, rowNumber) -> resultSet.getLong(1),
                zoneId,
                unavailableSeatId,
                end,
                start);
    }

    boolean hasActiveBooking(String userId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM booking WHERE user_id = ? AND state IN (" + ACTIVE_STATES + ")",
                Integer.class,
                userId);
        return count != null && count > 0;
    }

    int creditScore(String userId) {
        Integer delta = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(delta), 0) FROM credit_ledger WHERE user_id = ?",
                Integer.class,
                userId);
        return 100 + (delta == null ? 0 : delta);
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

    Policy currentPolicy() {
        return loadPolicy(
                """
                SELECT version, params FROM policy_version
                WHERE status = 'ACTIVE' ORDER BY version DESC LIMIT 1
                """);
    }

    private Policy policyForVersion(int version) {
        return loadPolicy("SELECT version, params FROM policy_version WHERE version = ?", version);
    }

    private Policy loadPolicy(String query) {
        return loadPolicy(query, new Object[0]);
    }

    private Policy loadPolicy(String query, Object... parameters) {
        return jdbcTemplate.queryForObject(query, (resultSet, rowNumber) -> {
            try {
                JsonNode params = objectMapper.readTree(resultSet.getString("params"));
                return new Policy(
                        resultSet.getInt("version"),
                        requiredInt(params, "grace_period_minutes"),
                        requiredInt(params, "away_timeout_minutes"),
                        requiredInt(params.path("max_booking_minutes"), "single"),
                        requiredInt(params.path("max_booking_minutes"), "daily"),
                        requiredInt(params, "credit_threshold"),
                        requiredInt(params, "waitlist_capacity_per_slot"),
                        requiredInt(params, "waitlist_confirm_timeout_minutes"),
                        creditDeltas(params.path("credit_rule_deltas")),
                        creditTiers(params.path("credit_priority_tiers")));
            } catch (IOException exception) {
                throw new IllegalStateException("Active policy contains invalid JSON", exception);
            }
        }, parameters);
    }

    private static int requiredInt(JsonNode node, String name) {
        JsonNode value = node.get(name);
        if (value == null || !value.canConvertToInt()) {
            throw new IllegalStateException("Policy parameter is missing or invalid: " + name);
        }
        return value.intValue();
    }

    private static Map<String, Integer> creditDeltas(JsonNode node) {
        Map<String, Integer> deltas = new HashMap<>();
        node.fields().forEachRemaining(entry -> {
            if (!entry.getValue().canConvertToInt()) {
                throw new IllegalStateException("Invalid credit delta for " + entry.getKey());
            }
            deltas.put(entry.getKey(), entry.getValue().intValue());
        });
        return Map.copyOf(deltas);
    }

    private static List<CreditTier> creditTiers(JsonNode node) {
        if (!node.isArray()) {
            throw new IllegalStateException("Policy credit_priority_tiers must be an array");
        }
        List<CreditTier> tiers = new ArrayList<>();
        for (JsonNode tier : node) {
            tiers.add(new CreditTier(requiredInt(tier, "min_score")));
        }
        return List.copyOf(tiers);
    }

    private static BookingEngineException stateConflict(BookingRecord booking) {
        return new BookingEngineException(
                "BOOKING_STATE_CONFLICT",
                "Booking cannot transition from " + booking.state());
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
            int waitlistCapacity,
            int waitlistConfirmTimeoutMinutes,
            Map<String, Integer> creditDeltas,
            List<CreditTier> creditPriorityTiers) {
    }

    record CreditTier(int minimumScore) {
    }

    private record Replay(String operation, long bookingId) {
    }

    private record Seat(String zoneId, String label, String status) {
    }

    private record Slot(LocalDateTime start, LocalDateTime end) {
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
