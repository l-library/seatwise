-- Weekly forecasts reconstruct presence as of their anchor, without current-state leakage.
CREATE SQL SECURITY DEFINER VIEW v_forecast_presence_events AS
SELECT b.id AS booking_id, SHA2(b.user_id, 256) AS user_ref, s.zone_id,
       b.slot_start, b.slot_end, b.created_at,
       e.event AS event_name, e.at AS event_at, e.id AS event_id
FROM booking AS b
JOIN seat AS s ON s.id = b.seat_id
JOIN booking_event AS e ON e.booking_id = b.id
WHERE e.event IN ('STATE_IN_USE', 'STATE_AWAY', 'STATE_FINISHED',
                  'STATE_NO_SHOW', 'STATE_CANCELLED');

GRANT SELECT ON seatwise.v_forecast_presence_events TO 'seatwise_ro'@'%';
