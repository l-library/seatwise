-- C1 reads only the aggregate capacity view; the application already reads
-- the D1/D3 result tables, but the view was previously granted only to the
-- prediction read-only account.
GRANT SELECT ON seatwise.v_prediction_zone_capacity TO 'seatwise_app'@'%';
