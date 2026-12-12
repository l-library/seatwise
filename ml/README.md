# ml — 离线数据管线与预测模型

`ml/` 只做离线清洗、训练与回测，不参与运行时；运行时由后端 `prediction` 模块加载 `ml/models/` 下的 ONNX 工件。

## 数据

原始数据不进仓库（`ml/.gitignore` 忽略 `data/`），本地目录结构：

```
ml/data/
├── dataverse_files/                     # HKUST DataSpace WiFi 计数（195 个 csv）
└── kth/train-00000-of-00001.parquet     # KTH 六区域占用率（0-100）
```

课程资料目录里的 `dataverse_files/` 与 `hf_kth_occupancy/data/` 可复制到上面的位置；没有数据时 `quality`/`backtest` 会直接报文件缺失，不会伪造结果。

## 命令

```bash
uv sync
uv run python main.py --task quality      # 六维闸门 -> reports/quality.json
uv run python main.py --task train        # B3/D2 + ONNX -> models/
uv run python main.py --task backtest     # 固定时间切分 -> reports/backtest.{json,md}
uv run pytest -q
```

## 产物

| 文件 | 用途 |
|---|---|
| `models/b3_demand.onnx` + `b3_contract.json` | B3 日需求（profile×level），7 维输入 |
| `models/d2_find_seat.onnx` + `d2_contract.json` | D2 可用率回归，13 维输入，Clip 到 [0,1] |
| `models/parity.json` | Java/Python 一致性夹具（5 组输入 + 期望值） |
| `models/b1_b2_assumptions.json` | B1 停留时长、B2 爽约率的假设分布（无真实标签） |
| `reports/quality.json` | 6 维 × 2 数据集共 12 条质量记录 |
| `reports/backtest.md` | MAE 对照、分档校准、coverage、数据窗口 |

## 口径与假设

- HKUST 用 `All-Floors/Total`；楼层和与去重总量分开统计，不相加；62 个零需求日按 1 处理（B3 取 log）。
- KTH 占用率已归一化到 [0,1]，剔除 81 个全零闭馆日，训练/回测窗口截至 2025-05-31。
- B1/B2 没有真实预约与签到标签，只用假设区间（停留 45–120 分钟、爽约 8–16%），接口 `context.assumptions` 与报告都会注明。
- WiFi/门禁计数是代理指标（R12），`proxy_metric=true`。
- 回测用固定时间切分（B3: 2018-09～2019-06；D2: 70/15/15），不做随机切分。

## 当前指标（2026-12-12 本地数据）

- B3 MAE 651.6 vs persistence 835.0，提升 21.9%
- D1 ratio 0.9776（α=0.9，验证集选择）
- D2 分档校准最大偏差 2.33pp，coverage 99.99%
