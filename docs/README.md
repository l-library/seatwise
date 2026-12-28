# 文档索引

需求、设计及带日期的验证证据。原始基线由提交 `13645f2` 从作业 2 材料导入；当前文件已随实现修订，不再声称与原提交 PDF 同版。图表保留原编号，历史证据保留当时口径。

`docs/` 只收 Markdown、图源、图和必要的汇总指标；原始数据、PDF、PPT、私有运行环境和日志不入库。

## 当前文档

| 路径 | 内容 |
|---|---|
| [SRS.md](SRS.md) | 需求基线 v9：UC-01～18、7.x 非功能目标、R1～R20 历史、第 13 章实现与验证状态 |
| [DESIGN.md](DESIGN.md) | 当前逻辑、部署和技术设计、ADR-1～12、领域概念、关键时序、界面与已知限制 |
| [design-evolution.md](design-evolution.md) | 相对 A2 导入快照的变化、取舍及课堂反馈回应 |
| [openapi.yaml](openapi.yaml)、[API.md](API.md) | 机器可读契约与 REST 说明；Apifox 从 OpenAPI 导入，前端类型由它生成；端点在契约中出现不代表已经实现 |
| [ONNX_CONTRACT.md](ONNX_CONTRACT.md) | 模型输入输出、特征契约及版本边界；冻结评估另说明当前路径和局限 |
| [evidence/physical-scenarios.md](evidence/physical-scenarios.md) | 签到、暂离、释放、候补、预测降级的测试、联调截图与复现命令 |
| [evidence/prediction-evaluation.md](evidence/prediction-evaluation.md) | 当前冻结 ONNX 的数据、切分、基线、分层与可靠性评估 |
| [evidence/prediction-evaluation-metrics.json](evidence/prediction-evaluation-metrics.json) | 完整分组指标、协议与校验值，不含原始用户数据 |
| [evidence/policy-replay-validation.md](evidence/policy-replay-validation.md) | 手算及敏感性、已知日额度差异、只读与接口测试 |
| [evidence/flow-semantics-regression.md](evidence/flow-semantics-regression.md) | PR #64 的流程语义修订及固定配置诊断；后续冻结评估见上项 |
| [evidence/jmeter-minimal-2026-12-21.md](evidence/jmeter-minimal-2026-12-21.md) | 同座竞争和幂等压测，含未达到性能目标的结果和范围 |
| [uml/](uml/)、[svg/](svg/) | 同名 PlantUML 图源及渲染结果，编号 5-1～5-6、D-1～D-10、A-6～A-10 |
| [figures/](figures/) | 场景截图和当前模型可靠性图 |
| [mockups/](mockups/) | A2 界面线框，不是当前页面截图 |

需求目标以 SRS 为准，当前架构与取舍见 DESIGN，接口以 OpenAPI 为准。当前实现能力和证据状态应同时阅读，避免将设计目标、历史 mock 和实际验证混为一谈。

## 历史数据分析

[evidence/reproduction-notes.md](evidence/reproduction-notes.md)、`evidence/evidence.json` 和 [fig/](fig/) 保留 A2 的 HKUST/KTH 数据分析与图 A-1～A-5，不代表当前模型或真实运营收益。旧 week2/week3/week4 文档按各自版本和日期阅读，不能由旧待联调描述推断当前接口状态，也不能把历史通过数改写为当前结果。

需要合法取得的本地原始文件；KTH 上游未声明再分发许可，原始数据不随仓库分发。A2 分析的复现入口为：

```bash
cd docs/evidence
python3 -m venv .venv
.venv/bin/pip install pandas pyarrow matplotlib holidays
.venv/bin/python parse_hkust_calendar.py   # 需要 hkust_calendar/*.pdf
.venv/bin/python evidence.py
.venv/bin/python make_figures.py
```

数据布局为 `dataverse-wifi/`、`kth/kth_library_occupancy.parquet` 和 `hkust_calendar/`，均被 gitignore。当前模型评估使用 `ml/data/`，具体路径与校验值见冻结评估，不把两个阶段的处理协议混用。

## 渲染与文档检查

已有 PlantUML、Graphviz 和中文字体时，从仓库根运行：

```bash
plantuml -charset UTF-8 -tsvg -o ../svg docs/uml/*.puml
python - <<'PY'
from pathlib import Path
for path in Path('docs/svg').glob('*.svg'):
    path.write_text(path.read_text(encoding='utf-8').rstrip('\n') + '\n', encoding='utf-8')
PY
git diff --check
```

图源使用 `Noto Sans CJK SC`。需要检查 SVG 文本、箭头、布局和链接，不以渲染命令退出 0 代替语义或可读性审查。图 D-4 为未实现生产候选，D-5/D-10 为领域概念；其余当前流程图按所述范围解读。
