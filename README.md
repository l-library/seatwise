# Seatwise

校园座位供需治理平台。"系统分析与设计"课程项目，3 人开发。

## 定位

校园预约系统已经商品化，选座、签到、超时释放不构成差异；场馆方仍缺量化依据：放多少座、放多久、高峰何时收紧、一条新规上线后究竟变好还是变坏。Seatwise 因此定位为座位供需的决策层，预约只是必要的底座（SRS 2.1）。

当前原型的能力与边界（[SRS 13](docs/SRS.md#13-实现状态与证据)）：

- **预约底座**：6 状态、6 类结算原因，签到、暂离与释放、超时回收、只追加的信用账本与申诉。区域签到不检测实际落座。
- **预测参考**：短期 D1/D2 与独立一周模型提供占用分位和阈值代理概率；预测不参与预约、释放或计分。B1/B2/D3 使用假设或 mock，未由真实行为标签标定。
- **治理工具**：未来时段候补、信用优先、政策版本化及四参数历史事件重放。候补只有页面内获位提示；超额准入、峰值强制轮换、完整通知、LLM 和因果归因未实现，不能按已完成能力演示。

数据侧：HKUST WiFi 统计用于需求分析，不能当作座位占用；KTH 区域数据用于离线模型验证，原始数据未声明再分发许可，不随仓库分发。演示库是合成预约事件，不是真实图书馆试点。跨图书馆、跨人群及公开数据到预约事件代理的迁移均未验证，不能由模型指标推导实际利用率收益。

## 一键演示

准备Docker Compose和Python 3，然后在仓库根运行：

```bash
python scripts/demo.py up
```

打开 <http://127.0.0.1:8081>。账号为 `student`、`student2`、`admin`、`operator`，密码均为 `demo`。演示使用独立项目和数据卷；原有8080服务及其数据保留。

| 身份 | 从哪里开始 | 可以看到什么 |
|---|---|---|
| 学生 `student` | 找座、信用 | 一层满员，可换区预约或加入候补；查看计分规则与申诉 |
| 学生 `student2` | 我的预约 | 签到、暂离、返回与离座；取消未来时段预约后，候补页可刷新获位提示 |
| 管理员 `admin` | 运营看板、政策模拟 | 28天区域利用差异与空置损失，按历史预约事件重放四项可调政策参数，保存政策草稿 |
| 运维 `operator` | 模型运维、开关与告警 | 当前模型、上一稳定版本、发布及回滚、开关与监测状态 |

签到使用正常签名校验；将以下预约号替换成启动命令输出的student2预约号，生成座位码：

```bash
python scripts/demo.py code bkg_170435
```

演示也提供签到设备模拟器：打开 <http://127.0.0.1:8081/device>，使用 `demo.py up` / `demo.py reset` 输出中打印的设备代码与设备密钥登录。设备绑定到首个演示区域（`Ångdomen`），登录后显示 60 秒有效的区域二维码；学生在“我的预约”点击“扫码签到”扫描该二维码提交本人签到。设备凭据由脚本随机生成并保存在本机 `.env.demo`（权限 0600），重置后重新写入并打印；仓库不提交固定密钥。

重置演示场景与日期使用一条命令，只重建 `seatwise-demo` 的专用卷：

```bash
python scripts/demo.py reset --confirm seatwise-demo
```

演示装入三层场馆、底图标点和28天预约事件（30/60/90 分钟预约、0–25 分钟签到、5–25 分钟暂离及返回/提前离座/爽约变化）；报表、预测及模拟由正常任务和API生成。mock与训练模型共用ONNX加载、打分、发布校验及回滚路径。一周预测与两小时预测都读取运行库中的预约事件；一周预测以最后一个完整上海历史日为锚点，由独立的 `ZONE_FORECAST_7D` 模型直接使用所选区域连续 28 天的逐小时历史，预测随后七天每小时占用与阈值代理概率。启动会检查两条预测路径，无需 KTH/HKUST 原始文件或 Python ML 环境。

## 架构（DESIGN 2、3）

当前 Compose 只有 `web`、`api`、`mysql` 三个容器。api 是模块化单体，核心包为 booking / credit / policy / insight / prediction，另有 auth / device / facility / ops / audit / common。超时释放、候补、指标汇总和短期预测预计算在单个 api 中执行；漂移检测按需调用，不是定时持续监控。一周预测按查询推理。`ml` 只负责离线训练、评估和 ONNX 导出，不在运行链路中。

四条硬约束：

- 预测只读业务库、只写 `occupancy_prediction` / `waste_estimate` / `simulation_report` 三张结果表，由数据库账号隔离。
- 并发正确性落在数据库：唯一索引 + 行锁 + 状态断言；四类写操作的幂等键是 `(业务键, op, version)`。
- 政策版本、各模型族活动指针及功能开关分别管理。模型和校历加载、受限数据查询、Spring 应用内释放事件已有实现；原设计的四个 `*Port` 接口尚未逐一实现，不宣称已接通 CAS、传感器或教务系统。
- 核心流程不依赖预测或 LLM。L1（一句话 → 检索参数）仍为可选设计，当前未实现，`llm` 与 `oversell` 不能开启。

## 非目标（SRS 4.1）

对话式助手、政策文本抽取、申诉草拟、运营问答；摄像头与传感器；对接真实校方系统；多校区、支付、原生 App；模型或 LLM 自动执行有副作用的动作。

## 目标与验证状态

下表是需求目标，不是已达成结果。当前证据见[场景验证](docs/evidence/physical-scenarios.md)、[冻结模型评估](docs/evidence/prediction-evaluation.md)、[政策重放验证](docs/evidence/policy-replay-validation.md)和[压测记录](docs/evidence/jmeter-minimal-2026-12-21.md)。

| 维度 | 指标 |
|---|---|
| 并发 | 100 并发抢同区域最后 1 座，重复分配 0；四类写操作重放 100 次结果一致 |
| 性能 | 常规接口 p95 ≤ 300 ms、p99 ≤ 800 ms；预测查询 p95 ≤ 150 ms；≥ 20 req/s |
| 预测 | 日粒度需求相对 persistence ≥ 20%；30 分钟前瞻不劣于 persistence 10%；分档校准偏差 ≤ 5 pp；coverage ≥ 90% |
| 可用性 | 表单预约 ≤ 3 步、签到 ≤ 2 次点击；WCAG 2.1 AA；375 px |
| 治理 | 有效利用率 +5%（中性档，区间 +1.8%～+11.0%）、浪费座·分钟 −30%、找座失败率 −25% |
| 成本 | 预测单机 CPU、无外部调用费；L1 单次 ≤ ¥0.01，超月预算自动关闭 |

短期四段平均 MAE 为 0.033593（基线 0.059442），一周为 0.126389（基线 0.129930）；两者数据协议和基线不同，不能合并成一个改善率。一周高负载及部分区域×天数组合可靠性不足，短期 P90 较远时段覆盖不足。已有同座竞争压测无重复分配，但 p95 为 672 ms，未达到 300 ms 目标；它不覆盖区域最后配额或持续 20 req/s。治理收益、真实找座成功及参与者可用性指标未验证。

政策重放不生成补位新到达，`coverage` 仅表示有预约记录的日期占比。已爽约记录仍计入重放日额度，与在线规则不一致；结果不能当成在线决策的等价输出。

## 历史里程碑（SRS 4.2）

以下是原实现划分，完成状态与保留目标见 SRS 13，不以阶段编号宣称验收通过。

| 阶段 | 内容 | 退出准则 |
|---|---|---|
| M1 | 预约引擎：状态机、事务 + 行锁、幂等释放、签到 | 100 并发 0 超卖；释放重复 100 次一致；预约 3 步内完成 |
| M2 | 信用治理、管理后台、报表、申诉 | 5 条计分规则可配；3 张报表可导出；申诉闭环且留痕 |
| M3 | 数据接入与清洗、B1–B3、找座概率与建议、回测与校准 | 日粒度 +20%；30 分钟不劣 10%；校准 ≤ 5 pp；coverage ≥ 90% |
| M4 | 期望浪费、超额准入、政策模拟与归因、开关与回退 | 四项参数可调的历史预约事件重放模拟报告；配额一键关闭；回退不丢数据 |
| M5 | 指标全量测量、降级、演示 | 7.7 每项有结果；关模型与 LLM 下主流程可完成 |

## 仓库结构

```
seatwise/
├── backend/   Spring Boot 4 / Java 25 模块化单体（Maven Wrapper）
├── frontend/  React 19 + TypeScript 6 + Vite 8（pnpm）
├── ml/        离线训练与数据脚本（Python 3.14，uv），不进运行时
└── docs/      需求基线、设计正文、实测证据与图源
```

## 技术栈

- 前端：React 19 + TypeScript 6 + Vite 8，pnpm，lint 用 oxlint
- 后端：Java 25 + Spring Boot 4.1.1，Maven Wrapper，MySQL 8（业务写账号与预测只读账号）
- ML：Python 3.14（uv），离线训练；在线打分用 ONNX Runtime for Java
- 接口：OpenAPI + Apifox，契约先行
- 部署：Docker Compose，web + api + MySQL 三个运行时容器；API 只读挂载工件和校历，数据库卷持久化
- 外部 LLM：未接入；L1 仅保留设计，不是可用功能

## 文档

- [PLAN.md](PLAN.md)：四周实现计划，按周拆任务与验收口径
- [docs/SRS.md](docs/SRS.md)：需求基线 v9，保留需求目标并列明实现与验证状态
- [docs/DESIGN.md](docs/DESIGN.md)：当前逻辑、部署、技术设计、ADR 与已知限制
- [docs/design-evolution.md](docs/design-evolution.md)：相对 A2 导入快照的变更及课堂反馈回应
- [docs/evidence/](docs/evidence/)：实测数字、复现口径与已知限制
- [docs/uml/](docs/uml/) 与 [docs/svg/](docs/svg/)：图源与渲染
- [docs/mockups/](docs/mockups/)：S1～S5 界面线框

工程约定见 [AGENTS.md](AGENTS.md)（agent）与 [CONVENTION.md](CONVENTION.md)（人）。

## 本地 MySQL

复制 `.env.example` 为 `.env`，为四个密码设置各自至少 32 位的字母数字值，然后启动数据库：

```powershell
Copy-Item .env.example .env
docker compose up -d mysql
```

初始化会创建 `seatwise_app` 业务账号、`seatwise_ro` 预测账号和独立的 `seatwise_migrator` 迁移账号。Flyway 使用迁移账号建表，并在 V3 迁移中为运行账号授予逐表权限：业务账号可读写区域、座位、预约、政策、候补与幂等表；预约事件和信用账本只允许追加；预测结果表对业务账号只读。预测账号只读区域/时段聚合视图、模拟重放用的伪匿名预约事件视图（不含用户明文身份），并只写三张预测结果表，不能读取用户预约明细。不要将迁移账号凭据用于应用运行时。

运行后端时不需要手工导出数据库变量：`backend` 启动会通过 `spring.config.import` 自动读取仓库根的 `.env`（文件不存在则忽略）。因此 `cd backend && .\mvnw.cmd spring-boot:run` 就能连库；需要指向别的库时，仍可用 `SPRING_DATASOURCE_URL`、`SPRING_DATASOURCE_USERNAME`、`SPRING_DATASOURCE_PASSWORD`、`SPRING_FLYWAY_URL`、`SPRING_FLYWAY_USER`、`SPRING_FLYWAY_PASSWORD` 环境变量覆盖（优先级高于 `.env`）。迁移账号只给 Flyway 用，应用运行时用业务账号。

## Docker Compose 运行前后端

需要 Docker Engine / Desktop 和 Compose v2+，宿主机无需安装 Java、Node 或 pnpm。前端在 Node 24 + pnpm 12.18.0 中构建，由 Nginx 托管；后端在 JDK 25 中构建，用 JRE 25 运行。

首次使用时复制 `.env.example` 为 `.env`（已有 `.env` 不要覆盖），替换四个数据库密码、签到密钥及设备二维码签名密钥 `SEATWISE_DEVICE_QR_SECRET`。数据库密码必须各自至少 32 位、仅含字母数字，签到密钥与设备二维码签名密钥均至少 32 个字符。示例值仅供占位。

```bash
docker compose up -d --build --wait
docker compose ps
python scripts/check-compose.py
```

默认访问 <http://127.0.0.1:8080>。冒烟脚本需要 Python 3，仅检查静态资源、SPA 深链接、API 转发及未认证请求，不创建业务数据。宿主机端口可通过 `.env` 的 `WEB_PORT` 修改；修改后将新地址传给脚本，例如 `python scripts/check-compose.py http://127.0.0.1:18080`。

- `web` 将 `/api/` 原路径转发给 `api:8080`，其他页面支持 React Router 深链接。前端是正式构建，不启用开发 mock。
- `api` 不发布宿主机端口，使用 `mysql:3306`，由独立迁移账号执行 Flyway；业务及预测仍使用各自的受限账号。API 健康检查要求未登录的 `/api/v1/zones` 返回 401，仅代表 HTTP 服务就绪，不是持续的数据库健康探针。MySQL 健康后启动 API，API 健康后启动 web。
- 当前仅部署单个 API 实例，并在其中启用预约超时与候补定时任务；汇总、预测任务沿用现有实现。不支持直接扩容 API；独立 worker 拆分尚未实现。
- MySQL 沿用 `mysql_data` 卷。只读挂载 `./ml/artifacts` 和 `./ml/data/external`；可用 `ML_ARTIFACTS_DIR`、`ML_EXTERNAL_DIR` 指定宿主机目录。模型或校历缺失时沿用应用降级逻辑；`SEATWISE_PREDICTION_ENABLED=false` 可关闭预测。离线训练不在容器运行链路中。
- 默认仅绑定本机，MySQL 也仅绑定本机。需要远程访问时配置 `WEB_HOST`，并在外层提供 HTTPS 和访问控制。当前 Flyway 会初始化 `student`、`admin`、`operator` 演示账号（密码均为 `demo`），**替换这些凭据前不可公开部署**。容器化本身不代表已完成生产安全加固。

```bash
docker compose logs -f api web
docker compose down
```

`down` 保留数据库数据；**不要添加 `-v`，否则会删除数据库卷**。已有数据库初始化后，修改 `.env` 不会自动修改库内账号密码，需要同步轮换数据库凭据，不能靠删卷解决。源码修改后重新执行带 `--build` 的启动命令；模型文件更新不需要重建镜像。

## 发布检查

对准备发布的Compose项目执行只读检查，项目名与环境文件需显式指定：

```bash
python scripts/demo.py check-release --project seatwise --env-file .env
python -m unittest discover -s scripts -p test_demo.py
```

发布检查阻止验收区域、`DEMO-`座位名、内部测试政策说明、`-test`模型及默认演示密码进入发布数据。mock模型不按名称排除。验收使用独立Compose项目；生产卷不承载验收写入，默认账号密码须轮换。

## 风险与对策（DESIGN 2.5）

| 风险 | 缓解 |
|---|---|
| WiFi 人数 ≠ 座位占用 | 只做需求侧口径；代理推断使用“估算”指标名，来源可查 |
| 缺少真实行为与迁移验证 | θ、爽约、停留、政策响应均未充分标定；超额准入保持关闭，假设情景不作为收益证据 |
| 需求结构或外部环境变化 | 当前只有按需短期 MAE、区域份额及校历有效期检查；运维人工判断关闭预测、回滚或重训，无自动闭环或天气识别 |
| 预测账号误写业务表 | 数据库权限 + "预测账号写业务表应全部被拒"的验收用例 |
| 单体耦合 | 要求通过应用服务边界调用、不跨模块读表；尚未完成全量依赖审计，分包本身不等于权限隔离 |
| 数据非本校 | 尚无真实本校日志，跨域效果未验证；合成演示不替代外部有效性验证 |
| 日额度重放与在线规则不同 | 已用固定案例复现；修复前不将重放用于自动政策选择或声称逐项等价 |
