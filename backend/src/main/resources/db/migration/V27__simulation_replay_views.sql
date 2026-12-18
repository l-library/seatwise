-- WP5: simulation replay reads pseudonymous booking/event history and zone capacity
-- through the read-only account; user identity is never exposed to the replay view.
CREATE SQL SECURITY DEFINER VIEW v_simulation_booking_events AS
SELECT
    b.id AS booking_id,
    SHA2(b.user_id, 256) AS user_ref,
    s.zone_id AS zone_id,
    b.slot_start AS slot_start,
    b.slot_end AS slot_end,
    b.state AS state,
    b.settle_reason AS settle_reason,
    b.created_at AS created_at,
    e.event AS event_name,
    e.at AS event_at,
    e.id AS event_id
FROM booking AS b
JOIN seat AS s ON s.id = b.seat_id
LEFT JOIN booking_event AS e
    ON e.booking_id = b.id
   AND e.event IN ('STATE_IN_USE', 'STATE_AWAY', 'STATE_FINISHED', 'STATE_NO_SHOW', 'STATE_CANCELLED')
WHERE b.state <> 'CANCELLED';

CREATE SQL SECURITY DEFINER VIEW v_simulation_zone_capacity AS
SELECT
    z.id AS zone_id,
    COALESCE(SUM(CASE WHEN s.status = 'ACTIVE' THEN 1 ELSE 0 END), 0) AS active_seats,
    TIMESTAMPDIFF(MINUTE, z.open_from, z.open_to) AS open_minutes
FROM zone AS z
LEFT JOIN seat AS s ON s.zone_id = z.id
WHERE z.status = 'ACTIVE'
GROUP BY z.id, z.open_from, z.open_to;

GRANT SELECT ON seatwise.v_simulation_booking_events TO 'seatwise_ro'@'%';
GRANT SELECT ON seatwise.v_simulation_zone_capacity TO 'seatwise_ro'@'%';
