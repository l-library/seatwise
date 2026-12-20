# 长期占用 v1 演示证据（B3-7D ratio × KTH baseline）

> 历史记录：该演示路径已被 R19 的独立 `ZONE_FORECAST_7D` 模型替换；当前口径见 [七天区域预测验证](zone-forecast-7d.md)。

日期：2026-12-18。范围是后端与契约；本轮不改前端页面。

## 固定口径

```text
锚点日 A = 最新 daily_demand_history.demand_date
目标日    = A+1 .. A+7

B3-7D：ONNX 内用 A-27..A 的 28 天需求作为初始历史，按 D+1..D+7 的日历特征
       做 7 步 rollout；每步用 P50 回填历史，最终一次输出 7×2 比例。
anchor_mean = mean(过去 28 天实际日需求)；7 天的比例分母都固定为它。

ratio_p50 = B3-7D_P50 / anchor_mean
ratio_p90 = B3-7D_P90 / anchor_mean

KTH 基线：simulation_history_log 中 A-27..A 的 30 分钟占用，
         按同一时钟小时聚合出 28 个日值，再取平均/P90。
占用 P50 = clamp(KTH 小时均值 × ratio_p50, 0, 1)
占用 P90 = clamp(KTH 小时 P90 × ratio_p90, 0, 1)
```

`find_seat_probability` 把上述长期占用 P50/P90、KTH 容量和当前时段特征交给现有
D2 ONNX。D2 没有长期重训，因此它是代理映射，不是新的长期找座模型。

B3-7D 是独立模型族 `DAILY_DEMAND_7D` 的 `b3-7d-2026w51`，输入为
`sequence[28,13]` 与 `target_features[7,14]`，输出 `[batch,7,2]` 比例；
后端只调用一次 ONNX。旧 `DAILY_DEMAND` 单日 B3 保留，不改变其契约。

## 数据和边界

- `daily_demand_history`（V28）是新增的 B3 需求背景表；`scripts/seed-daily-demand-history.py`
  用 28 天 HKUST 日需求值映射到 KTH 数据末尾的 28 个日期，source 标为
  `HKUST_DEMAND_REMAPPED`。这不是当前校园第 28 天的实测需求。
- KTH 基线来自既有 `simulation_history_log`，source 为 `KTH_FAKE`。KTH 与 HKUST
  的日期没有真实重叠；本路径只做同一时钟小时的 ratio transfer。
- 不新增结果写入表，按请求计算，保持预测隔离边界（只读输入、不写业务表）。
- B3-7D 测试集相对“上一日比例保持不变”的 persistence：7 个 horizon 平均
  p50 MAE 比例误差 0.296707，persistence 0.524968，相对改善 0.400296；
  p50/p90 覆盖率 0.671477 / 0.925445。相对“上周同星期比例”基线平均改善
  0.192068。它是课程演示模型，不把测试指标外推为当前校园长期精度。
- `p50_coverage` / `p90_coverage` 只作为离线诊断记录，项目没有对 B3-7D 设定
  90% 分位覆盖发布门槛；当前 g1 只检查相对 persistence 的误差改善。不要把
  SRS 中 D1 的 90% 覆盖要求或 API 的数据 `coverage` 口径当成 B3-7D 的校准门槛。
- `data_notes`、`proxy_metric=true`、`coverage`、`available`、模型版本和
  `insufficient_reason` 都在接口中返回；预测关闭、模型门禁失败、数据不足或
  覆盖不足时不返回数字。

## 本地种子步骤

```powershell
cd ml
uv run python experiments/b3_7d_quantile_data.py
uv run python experiments/train_export_b3_7d.py

uv run python ../scripts/seed-kth-simulation-log.py --from 2025-05-05 --to 2025-06-02
uv run python ../scripts/seed-daily-demand-history.py
```

种子后，`GET /api/v1/zones/{zone_id}/long-horizon-forecast` 会以最新
`daily_demand_history` 日期为锚点生成 7 天、24 小时的长期代理结果。
示例 KTH 种子窗口 `--to 2025-06-02` 是半开区间，最后可用日期为
`2025-06-01`，因此目标周从 `2025-06-02` 开始；若显式传 `from`，锚点是它的前一天。

## 自动验证

```text
./mvnw checkstyle:check                         passed
./mvnw -Dtest=LongHorizonForecastHttpTest test  7 tests, 0 failures, 0 errors
./mvnw -Dtest=PredictionFeaturesTest test       1 test, 0 failures, 0 errors
./mvnw test                                     311 tests, 0 failures, 0 errors, 42 skipped
pnpm check:api                                  passed
```

前端只改了 OpenAPI 生成的 `schema.d.ts` 和运维页的模型族标签；也跑了 `pnpm lint`、`pnpm test`
（308 passed）与 `pnpm build`；ML 侧 `uv run pytest -q` 为 36 passed
（含 B3-7D ONNX 输入输出契约与 rollout 输出检查）。

## 审查修复

- 长期序列按 Asia/Shanghai 本地日期生成 hour 0..23，再转换为内部 UTC 供 D2 使用；
  补充单日日期边界测试。
- 所有 B3-7D、D2 计算完成后再填充响应；D2 失败时 `unavailable()` 清空
  `demand_ratios`、`series` 和预测元数据；补充 D2 异常测试。
- B3-7D 评估前切到 `model.eval()`，重新训练/导出 artifact；新增 V30 刷新模型
  指标（V29 保留原迁移），更新 schema-test 与文档指标；补充 ONNX 重复推理和
  eval-mode rollout 一致性测试。
- CI 上 `BookingRateLimitMysqlTest` 并发首插出现 InnoDB 死锁；`RateLimitService`
  现在对瞬时并发冲突最多重试 3 次（计数事务 READ_COMMITTED），并补充 H2 重试测试。

## 后续

- 前端后续 PR 把相关 mock 数据扩到 28 天并展示 `proxy_metric` 与数据说明；
  本轮只更新 OpenAPI、生成的类型、必要的模型族标签，不改长期预测页面。
- 若要接入真实长期占用/找座标签，再讨论重训长期 D2、结果表和预热任务；
  本版不宣称长期精度或因果结论。

## 前端演示 D+5 10:00 所需补充

目标点是锚点后第 5 天（D+5）10:00，即 `target_start + 4 days` 的
`hour=10` / `slot_start=...+08:00`。真实后端链路需要：

1. 执行 V28/V29；`model_version` 中 `b3-7d-2026w51`（`DAILY_DEMAND_7D`）为
   ACTIVE，且当前 release 含 `b3-demand-7d-2026w51.onnx`；
2. 运行 `seed-kth-simulation-log.py` 和 `seed-daily-demand-history.py` 提供
   28 天 KTH 基线和 28 天 B3 需求历史；
3. 前端调用 `GET /zones/{zone_id}/long-horizon-forecast?days=7&granularity=hour`，
   在 `series` 中取 `slot_start = 2025-06-06T10:00:00+08:00`（或按
   `target_date` + `hour=10` 筛选）即可得到 `p50`、`p90`、
   `find_seat_probability` 与 `band`。

若前端使用 `weekTwoMock.ts` 的 mock 模式演示，需要补：

- 在 mock 路由白名单和读取分支中增加 `long-horizon-forecast`，支持
  `from`、`days`、`granularity=hour`；
- 在 mock 模型列表增加 `b3-7d-2026w51`（`DAILY_DEMAND_7D`、ACTIVE、g1 PASS），
  保留旧 B3 的展示不会冲突；
- 扩充为一份固定锚点的 7 天×24 小时 mock：至少包含 28 天 KTH 基线的
  24 个小时摘要（若前端不自行计算，也可直接 mock 的后端 7×24 series）、
  7 个 B3-7D 日比例、以及每点的 p50/p90/找座概率/band。为演示 D+5 10:00，
  固定锚点示例可取 `2025-06-01`，目标周 `2025-06-02..06-08`；
  D+5 10:00 为 `2025-06-06T10:00:00+08:00`；
- 展示 `proxy_metric=true`、`anchor_date`、`anchor_mean_demand`、模型版本和
  `data_notes`，不要把它画成真实校园长期预测；
- 若只扩了 28 天 KTH 占用 mock 而没有 B3-7D 比例/后端真实数据，只能展示
  基线，不能展示经过 B3-7D 的找座概率。
