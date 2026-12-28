# Seatwise 离线模型与评估

Python 只用于离线数据处理、训练、导出与验证，不在应用运行链路中。Java 使用发布目录中的 ONNX；模型输出不直接驱动预约、释放或计分。

## 数据与发布目录

```text
ml/data/
├── dataverse_files/   # HKUST WiFi 原始 CSV，不入库
├── kth/               # KTH 原始 parquet，不入库
└── external/          # 本地校历、假设和来源 manifest

ml/artifacts/
├── CURRENT_RELEASE    # 当前发布目录的相对路径
└── releases/          # 版本化 ONNX、特征契约和指标
```

HKUST 是需求代理，不等于并发座位占用。KTH 上游未声明再分发许可；本地已有数据用于方法验证，不随仓库分发，评估程序不自动下载。`external/` 中 KTH 校历为近似值，B1/B2 假设有来源标记；没有天气、真实教务课表或校园活动接入。

当前指针为 `releases/2026w51-20261220T071904Z-fefd0a17`。启动不需要重新训练，也不应为复现运行结果而覆盖发布目录。

## 先运行不改模型的检查

需要 Python 3.14 和 uv。首次安装在 `ml/` 执行 `uv sync`，其中 PyTorch 依赖较大；已有环境可使用 `--no-sync`。

```bash
cd ml
uv run --no-sync pytest -q
uv run --no-sync python evaluate_release.py --data-dir data --output-dir ../tmp/prediction-evaluation
```

评估加载已发布的冻结 ONNX，不训练、不改校准、不调门禁。输出完整分层结果和数据／工件校验值；拒绝把输出写进原始数据或发布目录，并确认评估前后发布文件与指针不变。需要操作者已有的原始 KTH 文件，缺失时不能用演示种子替代。

结果、切分、标签、重叠目标和清洗限制见[冻结模型评估](../docs/evidence/prediction-evaluation.md)。当前短期四段平均 MAE 为 0.033593（基线 0.059442），一周为 0.126389（基线 0.129930）；不同数据协议不能混成统一改善率。短期 P90、远期／高负载概率和跨域适用性仍有缺口。

## 当前在线路径

- D1：24 个历史半小时与时间／区域特征，输出未来 4 段 P50/P90；不依赖 B1/B3。
- D2：消费 D1 分位、容量及其他上下文。标签是 `future_utilization < 0.80`，不是观测到的找座成功。Java 对分位裁剪和顺序修复后再构造 D2 头，完整路径保留原始 D1 输出；冻结评估与该逻辑一致。
- 一周：独立 `zone-forecast-7d-v2.onnx`，输入 `features [batch,168,24]`，输出 `forecast [batch,168,3]`，三通道为 P50、P90、阈值代理概率。使用历史同周几／小时均值加分位残差，不走旧 B3-7D 比例换算链路。
- B1/B2/D3：假设或 mock，没有真实爽约、停留或浪费标签标定。D3 的 expected waste 不是政策重放的使用分钟。

线上历史由数据库预约状态事件构造，离线训练来自 KTH 区域测量。二者测量域与归一化尺度不同；合成演示日志只验证链路，不能验证迁移准确性。现有构建器排除 `>=100` 和全零日期的语义依据尚未独立确认，不把这些值直接称作异常或闭馆事实。

## 训练、回测与发布（有写入行为）

以下是维护命令，不是冻结评估步骤。在 `ml/` 下执行，先选择输出目录，避免无意改写现有报告或发布指针。

```bash
uv run python main.py --task quality --output-dir ../tmp/model-quality
uv run python main.py --task backtest --output-dir ../tmp/model-backtest
uv run python weekly_forecast.py --data-dir data --output-dir ../tmp/weekly-training
```

`backtest` 会在临时目录重新训练并评估候选，不是重新推理当前发布模型；一周训练同样会重新拟合。测试数据已用于诊断，不把在其上反复调整后的结果称为独立测试。

发布需要明确操作，并会生成新 release、移动指针：

```bash
uv run python main.py --task train --output-dir artifacts
uv run python weekly_forecast.py --publish --data-dir data --output-dir artifacts
```

一周发布保留其他族工件，通过其现有 g2/g3 后才移动指针。当前门禁没有覆盖全部区域×天数及高负载局部误差，PASS 不保证逐场景可靠。模型切换还受后端按族活动指针与门禁约束，不等于灰度流量或自动回滚。

`export_mock_models.py`、B3-7D 实验和旧 KTH 合成模拟脚本用于历史开发或对照，不是当前学生预测或政策模拟的运行入口；不要用它们重建当前发布结果。

## 政策模拟与模型的边界

当前 `/admin/simulations` 由 Java 的 `booking-replay-v1` 读取受限视图中的预约状态事件，按四参数重放并写 `simulation_report`。它不读取旧 `simulation_history_log/KTH_FAKE`，也不从 Python 文件播送预置报告。演示由 `scripts/demo.py` 生成合成预约事件后走同一 API。

重放不调用 D3、不生成新到达或行为响应；日额度存在与在线规则不同的已知差异。手算、敏感性及限制见[政策重放验证](../docs/evidence/policy-replay-validation.md)。
