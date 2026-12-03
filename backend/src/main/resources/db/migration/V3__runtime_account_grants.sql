-- Apply runtime privileges only after V1 and V2 have created all referenced objects.

GRANT SELECT, INSERT, UPDATE, DELETE ON seatwise.zone TO 'seatwise_app'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON seatwise.seat TO 'seatwise_app'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON seatwise.booking TO 'seatwise_app'@'%';
GRANT SELECT, INSERT ON seatwise.booking_event TO 'seatwise_app'@'%';
GRANT SELECT, INSERT ON seatwise.credit_ledger TO 'seatwise_app'@'%';
-- DESIGN 4.1: policy revisions are immutable; rollback only moves the active pointer.
-- Column-level UPDATE keeps params/version/operator/reason append-only while still
-- allowing publish and rollback to rewrite status and effective_at.
GRANT SELECT, INSERT ON seatwise.policy_version TO 'seatwise_app'@'%';
GRANT UPDATE (status, effective_at) ON seatwise.policy_version TO 'seatwise_app'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON seatwise.waiting_list_entry TO 'seatwise_app'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON seatwise.idempotency TO 'seatwise_app'@'%';

GRANT SELECT ON seatwise.v_prediction_booking_activity TO 'seatwise_ro'@'%';
GRANT SELECT ON seatwise.v_prediction_zone_capacity TO 'seatwise_ro'@'%';

GRANT SELECT, INSERT, UPDATE, DELETE ON seatwise.occupancy_prediction TO 'seatwise_ro'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON seatwise.waste_estimate TO 'seatwise_ro'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON seatwise.simulation_report TO 'seatwise_ro'@'%';

GRANT SELECT ON seatwise.occupancy_prediction TO 'seatwise_app'@'%';
GRANT SELECT ON seatwise.waste_estimate TO 'seatwise_app'@'%';
GRANT SELECT ON seatwise.simulation_report TO 'seatwise_app'@'%';
