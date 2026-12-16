-- Week 4 demo baseline. This specification change was explicitly approved by
-- the operator: current grace becomes 30 minutes, candidate becomes 60 minutes,
-- and the 30->60 report is not rolled back to 15->20.

UPDATE policy_version SET status = 'RETIRED' WHERE status = 'ACTIVE';

INSERT INTO policy_version (version, params, status, effective_at, operator, reason)
VALUES (2, '{
  "grace_period_minutes": 30,
  "away_timeout_minutes": 30,
  "max_booking_minutes": {"single": 240, "daily": 480},
  "credit_threshold": 60,
  "oversell_ratio_max": 0.05,
  "waitlist_capacity_per_slot": 20,
  "waitlist_confirm_timeout_minutes": 10,
  "credit_priority_tiers": [
    {"min_score": 95, "advance_booking_hours": 72},
    {"min_score": 85, "advance_booking_hours": 48}
  ],
  "peak_rotation_interval_minutes": 120,
  "credit_rule_deltas": {
    "R_NO_SHOW": -5,
    "R_AWAY_TIMEOUT": -2,
    "R_CHECK_OUT": 1,
    "R_SESSION_END": 0,
    "R_USER_CANCEL": 0
  }
}', 'ACTIVE', UTC_TIMESTAMP(), 'system',
  '人工确认周4演示：当前宽限期 30 分钟，模拟候选 60 分钟；不回退');

INSERT INTO simulation_report
    (simulation_id, baseline_policy_version, candidate_params, window_from, window_to,
     status, direction_only, results, data_notes, coverage, model_version, created_by)
VALUES
    ('sim_demo_30_60', 2, '{"grace_period_minutes":60}', '2025-05-05', '2025-06-02',
     'DONE', 0,
     '[{"key":"effective_utilization","baseline":0.220293,"candidate":0.220707,"delta":0.000414,"unit":"ratio","confidence":"MEDIUM"},{"key":"waste_seat_minutes","baseline":571252.059721,"candidate":526408.759808,"delta":-44843.299913,"unit":"seat_minutes","confidence":"MEDIUM"},{"key":"find_seat_failure_rate","baseline":0.134733,"candidate":0.142272,"delta":0.007539,"unit":"ratio","confidence":"MEDIUM"},{"key":"reject_rate","baseline":0.192434,"candidate":0.203393,"delta":0.010959,"unit":"ratio","confidence":"MEDIUM"}]',
     '["离线 KTH 演示报告：2025-05-05 至 2025-06-02，4 周、6 个区域、30 分钟聚合；11750 条 KTH 观测，28/28 天完整，覆盖率 0.9993，模拟事件 86380。","KTH 仅提供区域占用背景；预约、签到、爽约、停留时长和到店尝试是合成行为层。","合成行为参数：B2 爽约率 12%；B1 停留时长使用 b1_b2_assumptions；预约时长 120 分钟；25% 的爽约可在 30-60 分钟内到店，宽限 60 分钟时放行；其余爽约仍为空置。","置信度按 coverage、窗口完整性、样本量和模拟事件数预先制定规则；ASSUMPTION_ONLY 演示报告置信度最高为 MEDIUM，不代表真实用户行为验证。","人工确认：当前宽限期 30 分钟、候选 60 分钟，规格变更不回退。","C3 的浪费指标使用 D3 期望浪费口径，不读取历史实际 waste。"]',
     0.999256, 'kth-demo-2026w51', 'offline-demo');
