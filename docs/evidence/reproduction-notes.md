# Attachment notes: evidence and reproduction

本目录存放设计正文第 0 章引用的实测数字与生成脚本；图表与图源在上级目录，用于复核，不参与系统运行。

## 文件

| 文件 | 内容 |
|---|---|
| `evidence.json` | 第 0 章引用的全部数字：六维质量指标、基线 MAE、校历解释力、漂移指标、稀缺度 |
| `../fig/` | 实测图表 A-1 到 A-5，与设计正文同源 |
| `../uml/` | 全部图的 PlantUML 源，按图号命名（`图A-6-扩展点与端口.puml`、`图D-1-系统上下文与容器图.puml`、`图5-1-用例图.puml`） |
| `../svg/` | 对应的渲染结果，同名 `.svg` |
| `evidence.py` | 从原始数据计算 `evidence.json` |
| `make_figures.py` | 由 `evidence.json` 渲染 `../fig/` |
| `parse_hkust_calendar.py` | 解析 9 份校历 PDF，输出学期与考试期区间 |
| `hkust_calendar_terms.json` | 上述解析结果（第三周管线使用 `ml/data/external/` 下的副本） |

图号与主文档一致：`5-x` 属需求基线，`D-x` 属设计模型，`A-x` 属本轮新增（扩展点、数据管线、
用户流程、目标推导）。`D-10` 是为汇报做的核心类图投影版，与正文图 D-5 重复，未收入正文，此处一并归档。

## 原始数据与 `ml/data`

两份公开数据未随仓库分发；第三周管线**只从 `ml/data` 引用数据**：

```
ml/data/
├── dataverse_files/            # HKUST 月度 CSV（*-wifi-raw.csv），不入库
├── kth/                        # KTH parquet，不入库
└── external/                   # 外部因素，入库
    ├── hkust_calendar_terms.json
    ├── kth_term_calendar.json  # 近似 KTH 学期，明确标注
    ├── b1_b2_assumptions.json
    └── manifest.json
```

| 数据 | 用途 | 获取方式 | 许可 |
|---|---|---|---|
| Wi-Fi Connection in HKUST Library | 需求侧主数据（2014-02 到 2022-05，98 个月，2,981 天） | DataSpace@HKUST，DOI `10.14711/dataset/RQXRQB` | CC0 1.0 |
| real-time-library-occupancy（KTH 图书馆） | 占用侧验证集（2024-12 到 2025-07，231 天，6 区域） | Hugging Face `davnas/real-time-library-occupancy` | 未声明，仅课程内方法验证，不随包分发 |
| HKUST 校历 | 学期、考试期、假期区间 | `registry.hkust.edu.hk/academic-calendar` | 公开页面 |
| KTH 学期 | 近似 term phase | 手工整理，`kth_term_calendar.json`，**近似而非官方** | 课程内使用 |
| 公共假期/课表/天气 | 未接入 | `manifest.json` 的 `missing` 明确列出 | — |

## 复现步骤

证据脚本（`evidence.py` 等）仍从本目录读取原始数据；第三周 ML 管线默认使用 `ml/data`：

```
cd ml
uv sync
uv run python main.py --task quality  # 六维闸门 -> ml/artifacts/quality.json
uv run python main.py --task backtest # 固定时间切分回测 -> ml/artifacts/backtest.json
uv run python main.py --task train    # 通过发布闸门后导出 ONNX
uv run pytest -q
```

`main.py` 的默认 `--data-dir` 是 `ml/data`，默认 `--output-dir` 是 `ml/artifacts`。质量或回测命令在输入文件缺失时会明确失败，不会以空数据生成报告。

2026w51 的 B3/D1/D2 离线训练与六版 ONNX 导出已经接入 `main.py --task train`；`train` 在临时目录训练并计算 gates，全部通过后才原子发布 artifacts，失败时保留旧工件；`backtest` 使用临时目录评估、不覆盖生产 artifacts。后端运行时只加载已导出的 ONNX，不执行训练。

## 第三周口径

- **外部因素**：HKUST 校历（in_term / exam / break + week-of-term）与近似 KTH 学期；公共假期、课表、天气、校园活动尚未接入，已在 `manifest.json` 与报告 `external.missing` 中声明。
- **G3 coverage**：按“有外部因素 + `valid_until` 时效”的区域×时段占比计算，目标 ≥90%；KTH 采样完整率只作诊断，不再冒充 G3。当前实测约 96.48%（HKUST 日覆盖）× 100%（KTH 槽位）。
- **B1/B2**：没有真实预约/签到标签，`b1_b2_assumptions.json` 只提供假设区间，导出 `ASSUMPTION_ONLY` 参数，不能当作训练结果。
- **B3/D1/D2**：B3 candidate 使用 28 日序列 + 41 维上下文，验证集校准后 P50 MAE 336.74（相对 persistence +59.67%）；D1 按已确认的设计只使用占用历史（不使用 B1/B3），自回归 Transformer 在 30 分钟 ahead 的 P50 MAE 0.01971（相对 persistence +34.13%），P90 coverage 91.36%；D2 使用 D1 的 P50/P90 + 容量/可用座位，标签为 `future_utilization < 0.80`，类别权重 `{0:1.5,1:1}`，按区域选择 Platt/isotonic 校准后测试 Brier 0.01484、总体校准偏差 1.36pp、最差区域校准偏差 3.65pp、AUC 0.9874。
- **版本切换**：每个族同时提供 candidate 与 `metrics.baseline=true` 的 persistence ONNX；persistence 用于切换验收，不冒充发布候选。
- **工件**：`ml/artifacts/` 下的 ONNX 与 `feature_contract.json` 用于 Java `OnnxRuntimeScorer` 的 parity 测试；Java/Python 误差要求 <1e-3。

KTH 容量代理在旧版回测中按原始时间轴上固定的 70% 边界；2026w51 最终 D1/D2 candidate 按完整时间戳做 55%/15%/30% 切分，容量只在训练时间段估计，四步标签跨切分边界的窗口直接丢弃，并在最终测试前用全部 pre-test 数据重训。HKUST 缺失、非数值、非有限或负计数触发质量失败，日聚合保留缺失，不把它当作真实的零需求。

2026w51 全量重训证据（2026-12-15）：系统 Python 3.13 + `torch 2.10.0+cu126`（RTX 4060）完整训练与导出耗时 150.8 秒，三个模型 gates 3/3 通过；D2 区域级最大校准偏差为 3.65pp。当前 artifacts 来自该次 GPU 重训；`uv` 官方环境使用同版本 CPU wheel，逐位浮点结果可能不同，但训练、gate 与原子发布链路相同。

## 已知限制

1. 两份数据都不是本校数据。改善目标的外推需要 Part III 以自建系统日志复核一次。
2. 拿不到公开的座位预约与签到记录，爽约率与停留时长用假设区间，可迁移比例 θ 是唯一未标定参数。
3. WiFi 人数是设备去重估算（连接数除人数 = 7.79），不是座位占用人数，只做需求侧口径。
4. “All-Floors” 是跨楼层去重值，楼层值分别计数，两者不得相加（只有 3.15% 的日期相等）。
5. KTH 学期是近似值；公共假期、课表、天气、活动未接入，coverage 只能证明已接入的日历因素，不等于官方全量外部因素。
