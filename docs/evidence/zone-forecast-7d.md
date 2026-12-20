# 七天区域预测独立模型验证（R19）

一周找座预测改为 `ZONE_FORECAST_7D` 族的 `zone-forecast-7d-v1.onnx`。模型直接接收
所选区域连续 28 天的小时历史，一次推理输出未来 168 小时的占用 `p50`、`p90` 与
`find_seat_probability`，不再经过 B3-7D 日需求比例或 D2 两小时模型。

## 数据与时间切分

- 输入契约 `hourly_7d_v1`：`features [batch,168,24]`，24 列及顺序见
  `ml/artifacts/feature_contract.json`。
- 训练段：78,486 行，标签截至 2025-04-15 23:00（上海时间）。
- 校准段：22,573 行，2025-04-16 至 2025-05-19。
- 留出测试段：22,131 行，2025-05-20 至 2025-06-29 23:00；门禁只读取这一段。
- 概率标签为目标小时利用率低于 0.80；整数小时聚合参与人数不足 5 或覆盖率不足
  0.90 时线上整包不出数，缺失观测不补零。

## 留出集结果

| 指标 | 模型 | 对照 |
|---|---:|---:|
| 占用 MAE | 0.101233 | 0.129930（基线） |
| Brier | 0.020575 | 0.022896（常数基准率） |
| 概率校准误差 | 0.021380 | — |
| P50 区间覆盖 | 0.621662 | — |
| P90 区间覆盖 | 0.972437 | — |

`g2`（概率校准）与 `g3`（相对基线改善）均为 `PASS`；发布前没有调整闸门阈值。
Python 概率与 ONNX 输出的最大绝对误差为 `6.55e-7`。概率校准为区域分层的单调
Beta（`regional_monotone_beta_log_loss`），参数随模型写入
`weekly_metrics.json` / release 契约。

复现命令：

```bash
cd ml
uv run python weekly_forecast.py --data-dir data --output-dir artifacts
```

## 在线路径与日期

`GET /api/v1/zones/{zone_id}/long-horizon-forecast` 默认取运行库中该区域最后一个
完整上海日历日为锚点，目标从次日开始；显式 `from` 时锚点为前一日。历史只来自
`ForecastHistoryService` 的只读事务快照（当前预约事件与状态事件），因此刷新或
重新演示都会跟随实际预约日期，不再依赖 `KTH_FAKE`、`daily_demand_history` 或
固定的 2025-06-02 演示窗口。归档的 KTH/HKUST 文件与旧 B3-7D 工件只用于离线对照。

`LongHorizonForecastHttpTest` 覆盖：默认锚点与目标日期、移动预约历史后锚点随之移动、
删除 `daily_demand_history` 仍可用、停用 B3-7D/短期模型不影响结果、缺少特征契约或
产物时 `available=false` 且序列为空、显式历史 `from` 不读取后续事件。
