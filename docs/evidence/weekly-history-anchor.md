# 一周预测历史链路验证

> 历史记录：该版本仍经 B3-7D 日需求比例与 D2 换算；R19 已替换为独立 `ZONE_FORECAST_7D` 模型，当前口径见 [七天区域预测验证](zone-forecast-7d.md)。

日期：2026-12-20。关联：Issue #52。

## 历史与日期

一周预测从只读事件视图重建同一窗口的全馆日需求及所选区域小时占用。
窗口为截至锚点的 28 个完整上海日历日；预测从次日开始。
跨午夜预约按实际覆盖的历史日处理，当前未结束的日历日不作为锚点。

在已有 `seatwise-demo` 数据卷执行 `python scripts/demo.py up` 后：

- V32、V33 迁移成功，未重置数据卷。
- 截至 2026-12-20 上海零点之前结束的 63,673 条预约、209,403 条关联事件，升级前后数量一致。
- 三个区域均返回 `available=true`、168 个小时点、`coverage=0.988095`。
- `anchor_date=2026-12-19`，`target_start=2026-12-20`，`feature_as_of=2026-12-19T23:59:59+08:00`。
- `baseline_source=BOOKING_EVENTS`，`model_version=b3-7d-presence-v1`。

另建临时 Compose 项目及空数据卷，以 8082/3308 端口运行相同启动函数，验证后删除该项目及卷：

| 区域 | 锚点 | 目标起点 | 小时点 | 覆盖率 |
|---|---|---|---:|---:|
| Ångdomen | 2026-12-19 | 2026-12-20 | 168 | 1.0 |
| KTH Library | 2026-12-19 | 2026-12-20 | 168 | 1.0 |
| Newton | 2026-12-19 | 2026-12-20 | 168 | 1.0 |

空库启动后，`daily_demand_history`、`simulation_history_log` 均为 0 行。
正常聚合任务和一周接口直接消费本次生成的预约与在座事件。

## 输入尺度

签到人数先除以输入窗口均值，再乘训练段确定的参考值 3188.109375。
ONNX 文件不变，变换与评估结果登记为独立版本 `b3-7d-presence-v1`。

复现命令（需要已准备的训练数据和 ML 环境）：

```bash
cd ml
.venv/bin/python experiments/b3_7d_quantile_data.py
cd ..
ml/.venv/bin/python scripts/check_weekly_demand_scale.py
```

工件：`b3-demand-7d-2026w51.onnx`。
SHA-256：`4683c002d5b322013771a9e7764667b26bd7fd086a8fa9732e2e5a0c86661a67`。
留出窗口：2018-09-01 至 2019-06-30，共 297 个七天窗口。

| 指标 | 结果 |
|---|---:|
| P50 比例 MAE | 0.375294 |
| persistence 比例 MAE | 0.524968 |
| 各 horizon 相对改善的均值 | 0.241166 |
| P50 覆盖率 | 0.683502 |
| P90 覆盖率 | 0.801347 |
| G1（均值改善至少 0.20） | PASS |

D+1 至 D+7 的相对改善依次为：0.156520、0.392325、0.401968、0.399726、0.378036、0.175716、-0.216127。
将同一历史人数乘 0.01、0.1、10、100，预测比例在 `atol=rtol=2e-5` 内一致。
HTTP 测试另验证每日 5 人与 50 人的需求比例相同，响应中的实际历史均值分别保留。

## 自动化检查

后端使用 JDK 25：

```bash
cd backend
./mvnw checkstyle:check package
./mvnw checkstyle:check -Dtest=ForecastHistoryServiceTest,LongHorizonForecastHttpTest package
```

- 全量：330 项，0 失败、0 错误、1 跳过；Checkstyle、打包通过。
- 补充跨午夜边界后专项：19 项全部通过；Checkstyle、打包通过。
- 跳过项为依赖外部凭据的 `PredictionReadOnlyTest.readOnlyAccountCannotWriteBusinessRowsOrModelPointers`。
  另在实际演示 MySQL 验证：只读账号可查询新视图，不能写预约或模型指针；应用账号不能查询新视图。四项均通过。
- 历史专项覆盖：移动历史锚点、旧历史窗口、上海日界、跨午夜和进行中预约、暂离/返回、真实零值与缺失、隐私过滤、历史截止后事件及预约当前状态、模型输入契约缺失。

```bash
cd frontend
pnpm gen:api
pnpm check:api
pnpm lint
pnpm build
pnpm test
```

40 个测试文件、349 项测试全部通过。API 类型无漂移，构建通过。
Lint 保留 4 条原有 React 警告，构建保留主 chunk 超过 500 kB 的提示。

```bash
python -m unittest discover -s scripts -p test_demo.py
python -m py_compile scripts/demo.py scripts/test_demo.py scripts/check_weekly_demand_scale.py
```

脚本测试 10 项通过，语法检查通过。`git diff --check` 通过。

## 浏览器联调

在 `http://127.0.0.1:8081` 登录学生端，查询座位并展开「查看一周找座预测」：

- 显示 2026-12-20 至 2026-12-26，以及历史截至 2026-12-19。
- 第五天按钮对应 2026-12-24，选中时刻为该日 10:00。
- 展开「数据详情」显示新来源、模型版本和上海日终时间。
- 界面文字检查通过，新增信息仅为历史截止日期。
