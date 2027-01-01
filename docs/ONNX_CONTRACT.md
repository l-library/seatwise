# ONNX 输入输出契约

本文档冻结 2026w51 运行时 B1 / B2 / B3 / B3-7D / ZONE_FORECAST_7D / D1 / D2 / D3 的 ONNX 输入头、输出头与版本切换方式。
机器可读契约模板见 [`ml/artifacts/feature_contract.json`](../ml/artifacts/feature_contract.json)；
当前运行 release 中的快照由 `ml/artifacts/CURRENT_RELEASE` 指针解析。

> 后续调优原则：只要新 ONNX 的输入头名称、形状、语义和输出头名称、形状不变，**只新增 ONNX 文件和 `model_version` 行，不需要改后端 Java 代码**。
>
> B3-7D 是例外：它把长期需求改成 `[batch,7,2]` 比例并新增 `target_features` 头，
> 因此使用独立模型族 `DAILY_DEMAND_7D` 和独立后端调用，不复用旧 B3 的输入输出契约。
>
> `ZONE_FORECAST_7D` 是当前一周预测的运行时模型族（R19）：输入 `features [batch,168,24]`，
> 输出 `forecast [batch,168,3]`。`DAILY_DEMAND_7D` 仅保留为离线对照，不再由接口调用。

## 1. 共同约定

- 类型：所有输入使用 `float32`；batch 维度为动态维度，运行时 batch 为 1。
- 加载：后端按 active `model_version.artifact_file` 加载 ONNX，不使用硬编码模型路径。
- 输入头：后端按输入头名称构造并传递，不按模型文件内部顺序猜测。
- 输出头：按输出名称读取：
  - B1：`stay_quantiles`、`mean_stay_minutes`
  - B2：`probabilities`
  - B3 / B3-7D / D1：`quantiles`
  - ZONE_FORECAST_7D：`forecast`
  - D2：`probabilities`
  - D3：`expected_waste_seat_minutes`
- 当前 candidate 版本：

```text
b3-2026w51
b3-7d-presence-v1
zone-7d-v3
d1-2026w51
d2-2026w51
```

- 当前 persistence 版本：

```text
b3-2026w51-persistence
d1-2026w51-persistence
d2-2026w51-persistence
```

- 当前 mock / assumption 版本（六个模型族各一份）：

```text
b1-stay-2026w51-mock
b2-noshow-2026w51-mock
b3-2026w51-mock
d1-2026w51-mock
d2-2026w51-mock
d3-waste-2026w51-mock
```

当前 artifact 文件：

| 模型族 | candidate | persistence | mock |
|---|---|---|---|
| B1 | — | — | `b1-stay-2026w51-mock.onnx` |
| B2 | — | — | `b2-noshow-2026w51-mock.onnx` |
| B3 | `b3-demand-2026w51.onnx` | `b3-demand-persistence.onnx` | `b3-demand-2026w51-mock.onnx` |
| B3-7D | `b3-demand-7d-2026w51.onnx` | — | — |
| ZONE_FORECAST_7D | `zone-forecast-7d-v2.onnx` | — | — |
| D1 | `d1-occupancy-2026w51.onnx` | `d1-occupancy-persistence.onnx` | `d1-occupancy-2026w51-mock.onnx` |
| D2 | `d2-find-seat-2026w51.onnx` | `d2-find-seat-persistence.onnx` | `d2-find-seat-2026w51-mock.onnx` |
| D3 | — | — | `d3-waste-2026w51-mock.onnx` |

- `feature_contract.json` 是输入头与特征语义的说明源；`model_version` 行的 `artifact_file` 指向具体 ONNX。

发布布局：

```text
ml/artifacts/releases/<release-id>/
  b1-stay-2026w51-mock.onnx
  b2-noshow-2026w51-mock.onnx
  b3-demand-2026w51-mock.onnx
  b3-demand-2026w51.onnx
  b3-demand-7d-2026w51.onnx
  b3-demand-persistence.onnx
  d1-occupancy-2026w51-mock.onnx
  d1-occupancy-2026w51.onnx
  d1-occupancy-persistence.onnx
  d2-find-seat-2026w51-mock.onnx
  d2-find-seat-2026w51.onnx
  d2-find-seat-persistence.onnx
  d3-waste-2026w51-mock.onnx
  feature_contract.json
  backtest.json
ml/artifacts/CURRENT_RELEASE   # 内容：releases/<release-id>
```

训练先完整写入不可变的 release 目录，再用临时文件 + `os.replace` 原子切换
`CURRENT_RELEASE`。后端 `PredictionScorer` 启动时解析该指针并固定使用同一 release；
发布中断最多留下未被指针引用的 staging/release，不会混用新旧批次。

## 2. B1：停留时长模型

### 输入头

| 名称 | 形状 | 语义 | 当前模型 |
|---|---|---|---|
| `target_features` | `[batch, 9]` | 目标时段小时/星期 | mock 忽略 |
| `zone_features` | `[batch, 7]` | 6 个区域 one-hot + 容量/100 | mock 忽略 |
| `stay_history` | `[batch, 8]` | 最近 8 次已完成停留时长，缺失补 0 | mock 忽略，预留 |
| `stay_history_mask` | `[batch, 8]` | 历史停留是否有效 | mock 忽略，预留 |
| `external_context` | `[batch, 3]` | 外部日历预留输入头 | mock 忽略 |

### 输出头

```text
名称：stay_quantiles
形状：[batch, 3]
位置 0..2：P05 / P50 / P95 停留分钟

名称：mean_stay_minutes
形状：[batch, 1]
含义：平均停留分钟
```

当前 mock 输出：

```text
stay_quantiles    = [45.0, 73.5, 120.0]
mean_stay_minutes = [76.8]
```

B1 没有真实签到/签退标签，当前是 `ASSUMPTION_ONLY`；mock 是常量函数，但输入头已经按未来训练模型冻结。

## 3. B2：签到/爽约模型

### 输入头

| 名称 | 形状 | 语义 | 当前模型 |
|---|---|---|---|
| `target_features` | `[batch, 9]` | 目标时段小时/星期 | mock 忽略 |
| `zone_features` | `[batch, 6]` | 6 个区域 one-hot | mock 忽略 |
| `booking_features` | `[batch, 2]` | `advance_hours`、`duration_minutes` | mock 忽略 |
| `history_features` | `[batch, 4]` | 历史爽约率、取消率、签到率、预约量 | mock 忽略，预留 |
| `history_mask` | `[batch, 4]` | 历史行为是否有效 | mock 忽略，预留 |
| `external_context` | `[batch, 3]` | 外部日历预留输入头 | mock 忽略 |

### 输出头

```text
名称：probabilities
形状：[batch, 2]
位置 0：P(正常签到)
位置 1：P(爽约)
```

当前 mock 输出：

```text
probabilities = [0.88, 0.12]
```

B2 是 `ASSUMPTION_ONLY`，没有真实预约结果标签。D3 读取位置 1 作为爽约概率。

## 4. B3：日需求分位数

### 输入头

| 名称 | 形状 | 语义 | 当前模型 |
|---|---|---|---|
| `sequence` | `[batch, 28, 13]` | 过去 28 个日需求序列 | 使用 |
| `context` | `[batch, 41]` | 目标日上下文、滞后项、滚动统计、日历 | 使用 |
| `timetable_context` | `[batch, 7]` | 课表预留输入头 | 不使用 |
| `holiday_context` | `[batch, 2]` | 节假日预留输入头 | 不使用 |

`sequence` 的 13 列：

```text
log1p(日需求)
weekday one-hot 7
in_term
exam
week_norm
month_sin
month_cos
```

`context` 包含：

```text
lag_1..lag_14
roll_mean_7 / 14 / 28
roll_std_7 / 14
recent_mean
weekday one-hot 7
weekday_x_recent 7
month_sin / month_cos
doy_sin / doy_cos
in_term / exam / week_norm
```

### 输出头

```text
名称：quantiles
形状：[batch, 2]
位置 0：P50 日需求
位置 1：P90 日需求
单位：去重用户数 / 天
```

### 运行时状态

Week5 起长期路径使用独立的 `B3_7D` 工件；旧 B3 保留在 `DAILY_DEMAND` 族，
长期路径不再由后端逐日递归。B3-7D 的输入输出如下。

## 4.1 B3-7D：未来 7 天需求比例（旧离线模型）

> R19 起接口改由 `ZONE_FORECAST_7D` 直接输出区域小时预测；下列 B3-7D 契约保留供旧工件和离线对照。

### 输入头

| 名称 | 形状 | 语义 | 当前模型 |
|---|---|---|---|
| `sequence` | `[batch, 28, 13]` | 锚点前 28 天，列与 B3 相同 | 使用 |
| `target_features` | `[batch, 7, 14]` | 目标 D+1..D+7 的已知日历特征 | 使用 |
| `timetable_context` | `[batch, 7]` | 课表预留输入头 | 不使用 |
| `holiday_context` | `[batch, 2]` | 节假日预留输入头 | 不使用 |

`target_features` 的 14 列：

```text
weekday one-hot 7
in_term
exam
week_norm
month_sin
month_cos
doy_sin
doy_cos
```

### 输出头

```text
名称：quantiles
形状：[batch, 7, 2]
horizon 0..6：D+1 .. D+7
位置 0：P50 日需求 / 锚点前 28 天平均日需求
位置 1：P90 日需求 / 锚点前 28 天平均日需求
单位：比例（无量纲）
```

模型在 ONNX 内执行 7 步 rollout：用 P50 回填 28 天序列，最后统一除以初始 28 天
平均需求。后端 `GET /zones/{zone_id}/long-horizon-forecast` 只调用一次
`quantiles`，读取 7×2 个比例；不再在后端循环调用 B3。

V33 登记的 `b3-7d-presence-v1` 复用同一 ONNX 文件，在后端先计算
`scaled[d] = daily_checkins[d] / mean(daily_checkins) * input_reference_demand`，
再把 `log1p(scaled[d])` 写入 `sequence` 首列。元数据必须声明
`input_transform=mean_normalize` 与正数 `input_reference_demand`（当前为 3188.109375，
由训练段历史窗口均值确定）；缺失时长期路径返回 `MODEL_UNAVAILABLE`。
ONNX 输出除以的是同一参考尺度，因此反向还原本地人数时该尺度抵消，输出仍为无量纲比例。
新版本的 G1 与尺度不变性检查由 `scripts/check_weekly_demand_scale.py` 复现，
结果见 [一周历史链路验证](evidence/weekly-history-anchor.md)。

## 4.2 ZONE_FORECAST_7D：七天区域小时预测

模型族 `ZONE_FORECAST_7D` 一次推理输出未来 168 小时的占用与找座概率。
V36 将默认版本切换到 `zone-7d-v3`（`hourly_7d_v2`）。Transformer 编码 28 天的小时历史，
用 168 个未来时段的特征作查询，输出占用 P50/P90。找座概率沿用 v2 的区域分层 Beta 校准支路。
回滚到 `zone-7d-v2` 时，`hourly_7d_v1` 仍只接收 `features`。两版输出契约相同。
训练与验证见 [v3 发布证据](evidence/weekly-transformer-v3.md)。

### 输入头

| 名称 | 形状 | 语义 |
|---|---|---|
| `features` | `[batch, 168, 24]` | 168 行按目标小时顺序排列（第 0 行为目标日 00:00）；每行 24 列，两版均使用 |
| `history` | `[batch, 28, 24, 3]` | 仅 `hourly_7d_v2`。按最早日至最近完整日、每日 00:00 到 23:00 排列，三个通道为占用比例、观测掩码、应观测掩码 |

当观测缺失时，占用通道填 0，观测掩码为 0。实测空座小时的占用也是 0，但观测掩码为 1。
KTH 训练时已识别的闭馆日应观测掩码为 0。预约事件运行时按既有覆盖率规则把 672 小时都计为应观测。

24 列依次为：7 个区域历史占用统计（`hour_mean`、`hour_p90`、`weekday_hour_mean`、`weekday_hour_p90`、`recent_hour_mean`、`window_mean`、`recent_mean`）、6 个时间周期特征（`hour_sin`、`hour_cos`、`weekday_sin`、`weekday_cos`、`weekend`、`horizon_fraction`）、5 个空座频率与覆盖统计（`weekday_hour_free_frequency`、`hour_free_frequency`、`weekday_sample_fraction`、`recent_free_frequency`、`window_free_frequency`），以及 6 个区域 one-hot（顺序固定为 `KTH Library`、`Newton`、`North Gallery`、`South Gallery`、`South-East Gallery`、`Ångdomen`）。列顺序以 `feature_contract.json` 为准。

### 输出头

```text
名称：forecast
形状：[batch, 168, 3]
位置 0：p50 占用比例（0..1）
位置 1：p90 占用比例（0..1，p50 <= p90）
位置 2：find_seat_probability（0..1，训练标签为占用比例低于 0.8）
```

模型内部已包含区域分层单调 Beta 校准；后端不再做第二步概率变换。
接口只输出前 `days` 天的记录，并校验 `p50 <= p90`、概率范围、有限值与 168 行长度。

## 5. D1：区域占用 P50/P90

### 输入头

| 名称 | 形状 | 语义 | 当前模型 |
|---|---|---|---|
| `sequence` | `[batch, 24, 10]` | 过去 24 个半小时占用历史 | 使用 |
| `target_features` | `[batch, 4, 9]` | 未来 4 个目标时段已知时间特征 | 使用 |
| `zone_features` | `[batch, 7]` | 6 个区域 one-hot + 容量/100 | 使用 |
| `external_context` | `[batch, 3]` | 外部日历预留输入头 | 不使用 |

`sequence` 的 10 列：

```text
utilization
hour_sin
hour_cos
weekday one-hot 7
```

`target_features` 每个目标时段 9 列：

```text
hour_sin
hour_cos
weekday one-hot 7
```

`zone_features`：

```text
zone_KTH Library
zone_Newton
zone_North Gallery
zone_South Gallery
zone_South-East Gallery
zone_Ångdomen
capacity_norm = capacity / 100
```

### 输出头

```text
名称：quantiles
形状：[batch, 4, 2]
horizon 0..3：对应 30 / 60 / 90 / 120 分钟后的占用
位置 0：P50 利用率
位置 1：P90 利用率
单位：0–1
```

D1 是自回归模型：先预测 30 分钟，再把预测的 P50 追加进历史继续预测；ONNX 输出的是已经滚动完成的 4 步结果。

D1 不使用 B1、B3；`external_context` 已由后端填入当前日历数据，但当前模型不使用它，未来新 D1 架构可以直接使用这个输入头。

## 6. D2：到场时点找座成功概率

### 输入头

| 名称 | 形状 | 语义 | 当前模型 |
|---|---|---|---|
| `d1_quantiles` | `[batch, 2]` | 目标时段 D1 的 P50/P90 | 使用 |
| `seat_context` | `[batch, 4]` | 容量、可用座位估计、不确定性 | 使用 |
| `target_features` | `[batch, 9]` | 目标时段小时/星期 | 使用 |
| `zone_features` | `[batch, 6]` | 6 个区域 one-hot | 使用 |
| `d1_path` | `[batch, 4, 2]` | D1 的 4 步完整路径 | 不使用 |

`seat_context`：

```text
capacity
available_p50 = capacity * (1 - p50)
available_p90 = capacity * (1 - p90)
uncertainty = p90 - p50
```

### 输出头

```text
名称：probabilities
形状：[batch, 2]
位置 0：P(找不到座)
位置 1：P(找到座)
```

后端读取位置 1。

### 语义边界

当前 D2 的事件是：

> 给定区域和到场时点，到场时能否找到空位

`slot_start` 是到场时点；`duration_minutes` 是预约/查询长度，当前不是 D2 的模型输入。30/60/120 分钟查询都读取同一个到场时点的 D2 概率，不再做半小时概率乘积。

如果未来改成“整个停留期间持续有座”的事件，需要重新定义标签、训练窗口级 D2，并新增时长相关输入头；这会改变本契约，不属于“仅替换 ONNX”的范围。

`d1_path` 已由后端填入 D1 的四步路径，当前 D2 不使用它；未来 path-aware D2 可以直接使用该输入头。

## 7. D3：期望浪费

### 输入头

| 名称 | 形状 | 语义 | 当前模型 |
|---|---|---|---|
| `stay_quantiles` | `[batch, 3]` | B1 的 P05/P50/P95 | mock 公式使用 |
| `mean_stay_minutes` | `[batch, 1]` | B1 平均停留 | mock 公式使用 |
| `no_show_probabilities` | `[batch, 2]` | B2 的 [签到, 爽约] | mock 公式使用 |
| `seat_context` | `[batch, 3]` | 容量、已预约座位数、预约时长 | mock 公式使用 |
| `target_features` | `[batch, 9]` | 目标时段小时/星期 | 预留 |
| `zone_features` | `[batch, 6]` | 6 个区域 one-hot | 预留 |
| `d1_quantiles` | `[batch, 2]` | D1 的 P50/P90 | 预留 |
| `external_context` | `[batch, 3]` | 外部日历预留 | 预留 |

`seat_context`：

```text
capacity
booked_seats
booked_minutes
```

### 输出头

```text
名称：expected_waste_seat_minutes
形状：[batch, 1]
单位：座·分钟
```

### 语义和 mock 公式

D3 只计算**预约行为导致的空置**，不包括未被预约的自然空闲座位：

```text
expected_waste =
    booked_seats * p_no_show * booked_minutes
    + booked_seats * p_show * max(booked_minutes - mean_stay_minutes, 0)
```

第一项是爽约浪费，第二项是提前离座后剩余时段浪费。D3 结果写入 `waste_estimate`；它不直接改变配额、政策或预约。

D3 当前没有真实浪费标签，mock 版本是公式函数而不是训练模型；用户可见展示必须标注 `ASSUMPTION_ONLY / mock`。

## 8. C1/C2/C3：不是 ONNX 模型

C1 配额建议、C2 引导排序、C3 政策模拟不冻结为 ONNX：

- C1 消费 D3 和 D1 上分位，输出建议值；G4、`feature_flag.oversell`、人工采纳仍在后端；
- C2 消费 D2、步行距离和可用区域，做过滤/排序/解释，输出最多 3 个候选；
- C3 重放历史事件，输出利用率、浪费、找座失败率、拒绝率与置信，并写 `simulation_report`。

它们仍需要输入输出契约，但不是模型 artifact，不支持用常量 ONNX 冒充真实模拟。

## 9. 后续只换 ONNX 的流程

满足以下条件时，后端不需要改代码：

1. 新 ONNX 使用本文档中已有的输入头名称和形状；
2. 新 ONNX 输出头名称和形状与当前契约一致；
3. 新架构使用的输入头后端已经能填数（例如 D1 的 `external_context`、D2 的 `d1_path`）；
4. 新模型仍然由 `model_version` 行的 `artifact_file` 指向。

操作流程：

```text
1. 离线训练并导出新 ONNX
2. 写入 / 更新 feature_contract（只有输入输出契约变化时才需要）
3. 新增 model_version 行，设置新的 artifact_file、trained_from/to、metrics、gates
4. 通过 admin API 切换 active 指针
5. 运行 PredictionParityTest 和 accept-prediction 验证
```

新版本不应修改已有版本的 `artifact_file`，而是新增版本行。persistence 版本使用 `metrics.baseline=true` 作为对比验收材料；候选版本仍必须通过 `gates`。

mock / assumption 版本用 `metrics.assumption_only=true` 标记；B1/B2/D3 的 mock 可以参与内部批量计算，但不能生成用户可见的正式数字。当前六个 mock 文件由 `ml/export_mock_models.py` 按本契约生成，未来替换训练模型时同样只新增 ONNX 和 `model_version`。

## 10. 哪些变化会需要改后端

以下情况不属于“只换 ONNX”：

- 新增输入头名称或改变输入头形状；
- 改变输出头名称或输出形状/语义（例如从 `[batch, 2]` 变成 `[batch, 4, 2]`）；
- 新模型需要后端尚未填充的输入头（例如 B3 的 `timetable_context` 或 D2 的新 `duration_context`）；
- 更换模型加载方式、输出概率含义或六字段/结果表契约；
- 新的模型族。

如果确实是其中一种变化，应同时更新 `feature_contract.json`、Java 特征构造/解析代码和测试。

## 11. 验证入口

- `backend/src/test/java/com/seatwise/prediction/PredictionParityTest.java`：检查 ONNX 输入输出形状和样例输出；
- `backend/src/test/java/com/seatwise/prediction/WasteBatchServiceTest.java`：检查 B1/B2/D3 mock 链和 `waste_estimate` 写入；
- `ml/test_mock_models.py`：检查六个 mock ONNX 的输入输出契约、常量值和 D3 公式；
- `scripts/accept-prediction.ps1`：运行时候选/结果检查；
- `ml/main.py --task train` / `backtest`：离线训练、导出和回测入口；
- `ml/artifacts/feature_contract.json`：机器可读输入头契约。
