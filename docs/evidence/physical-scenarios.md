# 现实场景与系统行为验证

验证日期：2026-12-27。代码基线：`a9612b6`（PR #64 合并后的 main）。

本文检验 Seatwise 课程原型在到馆签到、暂离返回、座位释放、候补和预测降级场景下的行为，记录测试方法、实际结果和复现步骤。验证期间未修改生产业务逻辑、API、模型或政策。

数据、角色和事件均来自测试夹具或合成演示数据。验证未招募参与者、未采集真实到馆记录，结果仅用于判断规则实现与交互是否符合设计，不能用于估计真实图书馆的运营效果。

## 1. 验证层次与边界

| 层次 | 方法 | 可以说明 | 不能说明 |
| --- | --- | --- | --- |
| HTTP 集成 | Spring Boot + MockMvc + H2；调用真实控制器、业务服务、令牌验证和账本写入 | 给定动作和时刻下的响应、状态、计分和重试结果 | 真实网络、MySQL 锁语义、摄像头识别和现场行为 |
| MySQL 集成 | 现有 Testcontainers 测试，实际启动 MySQL 8.0.36 | 签到与回收竞争、旧快照读取及相关数据库约束 | 生产负载下的延迟与可用性 |
| 页面交互 | 现有 Vitest + Testing Library 测试，HTTP 响应被替换 | 控件、获位刷新、过期提示、隐藏预测数字和迟到响应保护 | 页面与真实后端已完成联调 |
| 隔离演示 | 独立 Compose 项目，正常 web/api/MySQL 8.4 与合成数据 | 页面、HTTP 和持久化之间的实际衔接 | 真实用户体验、模型准确率、实际利用率改善 |

预约时间边界测试使用可控 `Clock`，并直接调用超时任务使用的服务入口；没有等待现实中的 15/30 分钟，也不据此声称验证了定时器准点触发。数据库生成的 `created_at` 等字段仍可能使用墙上时钟，不作为这条模拟时间线的依据。候补获位与确认仍有使用墙上时钟的路径，因此候补确认用例使用真实未来时段；该流程不受统一虚拟时钟控制。

测试 profile 的学生认证使用 `STUDENT:<id>`，仅用于业务集成测试；隔离演示使用正常账号登录。扫码测试通过真实设备登录接口和 QR 签发接口获取令牌，再提交到学生签到接口；它不包含真实摄像头扫码。

## 2. 物理事件、用户动作与系统状态

| 现实事件或意图 | 用户动作／可观测信息 | 状态与时间规则 | 当前系统不知道的事 |
| --- | --- | --- | --- |
| 准备到馆 | 选择区域、座位和未来时段，提交预约 | `PENDING_CHECKIN`；保存该预约的政策版本及签到截止时间 | 用户是否真的打算到馆 |
| 到达区域入口 | 登录本人账号，提交该区域设备签发的有效 QR | 在允许的签到窗口内转为 `IN_USE`；截止时刻本身不再接受签到 | 是否本人持设备站在现场；是否已坐下 |
| 签到后走向座位 | 无需再次操作 | `IN_USE` 不再进入“未签到超时”筛选；没有新增步行状态或步行计时 | 路线、步行时长、座位是否被他人占用 |
| 暂时离开 | 主动点“暂离” | `IN_USE → AWAY`；按政策快照计算暂离时限 | 未申报的离开、真实物品占座情况 |
| 暂离后返回 | 时限内点“返回座位” | `AWAY → IN_USE`；旧暂离起点不应导致之后误回收 | 是否真的返回 |
| 不再使用 | 点“主动离座” | `FINISHED / CHECK_OUT`；释放占用，按该政策记分 | 是否已经实际腾空座位 |
| 未到场、暂离超时或时段结束 | 用户可能不再操作；后台执行扫描 | 分别按 `NO_SHOW`、`AWAY_TIMEOUT`、`SESSION_END` 结算；重跑不重复计分 | 网络故障与故意不操作的区别 |
| 希望获得一个未来时段 | 加入该区域、起止时间一致的候补队列 | 释放／取消触发或后台补偿扫描后，生成 `OFFERED` 和待签到预约；限期确认 | 未打开页面的人是否已获知；不同起止时间的真实需求替代关系 |
| 预测暂不可用 | 仍可以使用预约、签到、暂离和离座表单 | 隐藏不可靠的预测数字；确定性业务规则继续工作 | 此时的真实找座成功率 |

这里的“释放”是解除系统预约占用，不是驱离或传感器确认座位已经空闲。`IN_USE` 表示系统已接受签到，不等于连续观测到物理占座。人工占座处置、现场识别和误判申诉不能被状态机本身替代。

## 3. 可重复执行的场景与结果

### S1：扫码后走向座位，不按旧签到期限回收

测试文件：`backend/src/test/java/com/seatwise/booking/BookingScenarioHttpTest.java`。参数化用例：`predictionFailureDoesNotBlockQrCheckInWalkingAwayReturnOrRelease`。

测试政策是测试数据库的版本 1：签到宽限 15 分钟、暂离时限 30 分钟；不是演示数据库当前的 30 分钟签到宽限。下表采用 UTC，括号内是北京时间。

| 时刻 | 实际执行与断言 |
| --- | --- |
| 02:50（10:50） | POST 创建 03:00–05:00 的预约，返回 201、`PENDING_CHECKIN`，截止时间为 `03:15Z` |
| 03:05（11:05） | 设备登录 → 签发区域 QR → 本人 POST 签到；返回 200、`IN_USE` |
| 03:16（11:16） | 调用回收服务；释放数为 0，重新 GET 仍为 `IN_USE`，无计分记录 |
| 03:20（11:20） | POST 暂离；返回 `AWAY` |
| 03:49:59（11:49:59） | 回收数为 0，仍为 `AWAY`；POST 返回后成为 `IN_USE` |
| 03:50（11:50） | 再运行回收；释放数为 0，不沿用旧暂离时间误释放 |
| 04:00（12:00） | 用两个不同幂等键提交主动离座；均返回 `FINISHED`，只生成一次终态事件和一笔 +1 账本 |
| 04:00（12:00） | 另一个合成用户成功预约该座位 04:00–04:30；返回 201，证明预约占用已解除 |

上述链路分别在 `PREDICTION_DISABLED`、`MODEL_UNAVAILABLE`、`NOT_READY` 三种条件下执行。每次先断言预测接口 `available=false`、`probability=null` 且原因匹配；LLM 保持关闭。三次均完成全部断言。它证明核心流程不依赖这些预测输出，不证明所有可能的服务故障均可恢复。

### S2：迟到与签到边界

`CheckInHttpTest` 验证：开始前 1 秒返回 `CHECK_IN_TOO_EARLY`；开始时刻、截止前允许签到；恰好到截止时刻返回 `BOOKING_STATE_CONFLICT`。`BookingConcurrencyTest.noShowReleaseCanBeReplayedWithoutDuplicateLedgerEntries` 验证：未签到过期后转为 `NO_SHOW`，首次回收 1 条，重跑 100 次均为 0，只有一笔 -5 账本。

`BookingMysqlConcurrencyTest` 另验证签到与回收竞争及 REPEATABLE READ 旧快照：结果只能是合法的签到或爽约结算；成功签到不能被持有旧读视图的回收事务重新当成未签到。该组并发测试运行于真实 MySQL，HTTP 场景测试使用的 H2 不承担这部分验证。

### S3：暂离及时返回与超时

及时返回由 S1 覆盖。`BookingConcurrencyTest.awayTimeoutIsAppliedFromThePolicySnapshot` 验证：暂离满 30 分钟前 1 秒不释放，恰好满 30 分钟释放 1 条，随后重跑为 0，终态事件只有一次，账本只有一笔 -2。

`awayBookingIsReleasedAtSessionEndBeforeAwayTimeout` 验证暂离时先到预约结束时间，应以 `SESSION_END` 结算、不产生暂离违规扣分；该用例通过调整数据库中的结束时间构造条件，不是用户可绕过预约时段的操作。

### S4：正常结束与主动离座

主动离座、不同键重试和重新预约由 S1 覆盖。`sessionEndReleasesCheckedInBookingWithoutRewardOrPenalty` 验证：通过 API 创建 03:00–03:30 预约并用区域 QR 签到；03:29:59 不释放，03:30:00 首次回收 1 条，重跑为 0；GET 返回 `FINISHED / SESSION_END`，本次无加减分。

### S5：候补获位、确认、过期与顺延

`futureSlotCancellationOffersAndConfirmationKeepsPendingCheckIn` 验证：使用真实未来的 UTC 次日 03:00–04:00（北京时间 11:00–12:00），一个用户先预约唯一座位，另两人通过 HTTP 入队。原用户取消后，第一人 GET 获得 `OFFERED` 和确认截止时间；两次不同键确认均返回同一 `PENDING_CHECKIN` 预约；队列状态为 `CONFIRMED`，另一人仍为 `WAITING`，不产生计分。**候补确认不等于到馆签到。**

`BookingConcurrencyTest.releasedSeatOffersToHighestCreditPriorityAndExpiredOffersAdvanceTheQueue` 验证过期与顺延：优先级更高者先获位；向过期处理入口传入超过期限的时间后，第一项过期，其待确认预约被取消，下一位获位。此处验证服务处理逻辑，没有现实等待十分钟。

页面层由 `frontend/src/pages/student/WaitlistSection.test.tsx` 的 8 个用例覆盖：显示服务端期限、确认后重读、过期 409 后重读、每轮查询完成后等待 15 秒再刷新、隐藏暂停／恢复立即读取、超过 20 条时读取后续分页、迟到响应不能撤回确认结果、网络失败保留旧结果并提示其可能过期。

页面测试使用替换的 HTTP 响应，覆盖页面内获位提示。短信、邮件、推送和完整站内通知服务尚未实现；分配路径只为尚未开始的相同时段补位，不支持已开始时段的现场即时排队补座。

### S6：缺少预测或模型时继续使用

S1 覆盖三种降级条件下的完整业务链路。其他降级测试包括：

- `PredictionQueryHttpTest`：短期结果缺失、模型闸门失败和覆盖不足时不返回概率。
- `LongHorizonForecastHttpTest`：历史不足、覆盖不足、模型契约不兼容等情况下清空一周预测字段。
- `frontend/src/pages/student/prediction.test.tsx` 与 `longHorizon.test.ts`：缺失上下文、错误时段／区域、低覆盖或不可用响应不能留下先前的预测数字。

本验证不评估模型准确率或天气适应性，未注入天气数据，也未检验当前监测能否及时识别下雨引起的分布变化。

## 4. 复现命令

从仓库根目录执行；先准备项目要求的 JDK、pnpm 依赖、Docker 和仓库内模型产物。`JAVA_HOME` 应指向可用的 JDK 25 或兼容版本；本机实际使用 JDK 27.0.1.1、编译目标 25。

```sh
# 新增的五个 HTTP 场景实例：3 个降级参数 + 正常结束 + 候补确认
cd backend
./mvnw checkstyle:check test -Dtest=BookingScenarioHttpTest

# 新增场景 + 所引用的时间、并发、降级用例
./mvnw test -Dtest=BookingScenarioHttpTest,CheckInHttpTest,DeviceCheckInHttpTest,BookingConcurrencyTest,BookingMysqlConcurrencyTest,PredictionQueryHttpTest,LongHorizonForecastHttpTest

# 完整后端校验，包含真实 MySQL Testcontainers 测试
./mvnw checkstyle:check package
cd ../frontend
pnpm lint
pnpm build
pnpm test
```

不要在现有数据库上执行这些测试夹具或重置演示数据。H2 数据库和 Testcontainers 数据库分别隔离；页面联调也须使用独立 Compose 项目和独立卷，不复用或删除原有演示卷。

## 5. 本次实际校验结果

| 校验 | 本次结果 |
| --- | --- |
| `BookingScenarioHttpTest` | 5 个实例通过，0 失败、0 跳过；包含在下方完整后端统计中，不另加总 |
| 后端 `checkstyle:check package` | BUILD SUCCESS；342 个实例，341 通过、0 失败、1 跳过；耗时 5 分 33 秒，包含真实 MySQL Testcontainers 用例 |
| 被引用的七个后端类 | `BookingScenarioHttpTest` 5、`CheckInHttpTest` 4、`DeviceCheckInHttpTest` 9、`BookingConcurrencyTest` 21、`BookingMysqlConcurrencyTest` 4、`PredictionQueryHttpTest` 9、`LongHorizonForecastHttpTest` 11；合计 63 个，在完整测试中均通过 |
| 权限探针补验 | 完整测试跳过的 `PredictionReadOnlyTest.readOnlyAccountCannotWriteBusinessRowsOrModelPointers`，随后指定本次隔离 MySQL 8.4 的只读账号单独运行；1 通过、0 跳过 |
| 前端 `pnpm test` | 40 个文件、357 个实例全部通过 |
| 前端 `pnpm lint` | 退出码 0；4 个已有告警：`QrScanner.tsx` 1、`DevicePage.tsx` 2、`SeatBookingPage.tsx` 1；验证期间未修改这些文件 |
| 前端 `pnpm build` | 成功；保留主 chunk 超过 500 kB 的已有体积告警 |
| 隔离 Compose 构建／启动 | 从上述代码基线构建 web/api 镜像，启动独立 MySQL 8.4 |

权限探针补验显式使用 `SEATWISE_RO_TEST_URL`、`SEATWISE_RO_TEST_PASSWORD`，指向新建的 `seatwise-scenarios` 数据库，不是对现有数据环境尝试写入。它检查业务表 INSERT 和模型指针 UPDATE 均得到权限拒绝；密码只在本机私有环境中传递，不写入本记录。

本机工具：OpenJDK 27.0.1.1（编译目标 25）、Node 26.15.0、pnpm 11.25.0、Python 3.14.10；Docker API 镜像使用项目 Dockerfile 的 JDK 25。ML 未改动，未运行模型准确率评估。

权限探针的单独补验不计入完整校验的通过数。第 4 节命令可重新生成测试结果；后端报告输出到 `backend/target/surefire-reports/`。运行环境文件和本机原始日志不随文档分发，复现不依赖这些文件。

## 6. 正常部署中的页面联调

使用全新的 Compose 项目 `seatwise-scenarios`，web 仅绑定本机 `127.0.0.1:18082`，MySQL 仅绑定 `127.0.0.1:13308`。初始化前核对该项目无既有卷和环境文件；沿用 `scripts/demo.py` 的 `seed_sql`，生成 49,782 条合成预约、161,925 条事件。数量用于交代夹具规模，不是实际用户数或真实样本量。原有 `seatwise-demo` 卷、`.env.demo` 和其他项目没有重置。

页面联调连接实际后端，未替换 HTTP 响应。初始预约由演示夹具生成；后续预约、取消、入队、确认和功能开关都经过正常接口。QR 通过正常设备接口获取后提交到签到接口，没有调用真实摄像头；页面按钮通过 DOM click 事件驱动，不据此声称验证了鼠标、触摸或现场扫码体验。

### 已执行的链路

1. `student2` 使用正常账号登录，读取夹具预约 `bkg_149735`（17:00–18:00，截止 17:30）。17:28:31 区域 QR 签到，实际落库 `STATE_IN_USE`。
2. 超过原截止时间后仍可暂离：17:30:39 生成 `STATE_AWAY`；17:30:57 返回并主动离座，落库 `STATE_IN_USE`、`STATE_FINISHED`、`SETTLED_CHECK_OUT`。本次账本核对为 1 笔、合计 +1。
3. 使用正常 operator 接口关闭预测。预测查询返回 `available=false`、`PREDICTION_DISABLED`、`probability=null`。
4. 在预测关闭的情况下，`student2` 成功创建 18:00–18:30 的预约 `bkg_149783`；查询该区域座位表，48 席全部为 `BOOKED`（47 条既有夹具占用 + 本次预约）。
5. `student` 使用正常账号接口登录，在该时段入队，页面先显示“候补中”。取消 `bkg_149783` 后，页面未手动重载便显示“待确认补位”，期限为 17:42；服务端实际期限为 `09:42:35 UTC`，页面只显示到分钟。
6. 在页面确认补位后显示“已确认”，预约列表刷新出 `bkg_149784`，状态仍是“待签到”，并提示 18:00 开放签到。候补确认与到馆签到是独立操作。
7. 再打开找座页并查询座位，显示“预测已关闭”，不显示预测概率；座位表与表单仍能正常读取和操作。

上述时间均为本次 2026-12-27 北京时间；数据库核对使用 UTC。正常运行的后台任务没有因为 `bkg_149735` 超过原签到期限而把它结算成爽约，但这一次短时演示不构成调度准点率测试。

### 截图索引

全部为合成演示数据；截图不包含密钥、会话令牌或签到二维码。

| 截图 | 可核对的页面事实 |
| --- | --- |
| [01 待签到](../figures/physical-scenarios/01-pending.png) | 签到窗口、区域签到说明、当前无计分 |
| [02 已签到](../figures/physical-scenarios/02-checked-in.png) | `IN_USE` 显示为“使用中”，明确不确认物理落座 |
| [03 暂离](../figures/physical-scenarios/03-away.png) | 暂离状态及返回入口 |
| [04 主动离座](../figures/physical-scenarios/04-check-out.png) | 已结束，主动离座计分 +1 |
| [05 候补获位](../figures/physical-scenarios/05-waitlist-offered.png) | 获位卡片、确认期限、页面内刷新及离开后不通知的边界 |
| [06 候补确认](../figures/physical-scenarios/06-waitlist-confirmed.png) | 候补已确认，预约仍待签到，未开始时不能签到 |
| [07 预测关闭](../figures/physical-scenarios/07-prediction-disabled.png) | 预测不显示数字，选座和区域查询仍在 |

### 复现联调环境

主要流程的精确、快速复现以第 4 节测试为准；截图联调采用相对当前日期的演示夹具。以下从仓库根目录启动**新环境**；环境文件使用 0600 权限且位于已 gitignore 的 `tmp/`。若检测到同名卷或环境文件则拒绝覆盖，应改用另一个独立项目名、文件路径和空闲端口，不要删除不属于本次验证的卷。

```sh
python - <<'PY'
import datetime as dt
import os
from pathlib import Path
import subprocess
import sys
sys.path.insert(0, 'scripts')
import demo

project = 'seatwise-scenarios'
f = Path('tmp/physical-scenarios/.env').resolve()
f.parent.mkdir(parents=True, exist_ok=True)
volumes = subprocess.check_output([
    'docker', 'volume', 'ls', '--filter',
    f'label=com.docker.compose.project={project}', '--format', '{{.Name}}'
], text=True).strip()
if volumes or f.exists():
    raise SystemExit('Refusing to overwrite an existing scenario environment')
v = demo.default_environment()
v.update(WEB_PORT='18082', MYSQL_PORT='13308')
with os.fdopen(os.open(f, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), 'w') as out:
    out.write(''.join(f'{k}={value}\n' for k, value in v.items()))
args = dict(project=project, env_file=f)
demo.compose('up', '-d', '--build', '--wait', **args)
if int(demo.database('SELECT COUNT(*) FROM booking;', **args)) != 0:
    raise SystemExit('Refusing to seed a nonempty database')
demo.compose('stop', 'api', 'web', **args)
demo.database('\n'.join(demo.seed_sql(
    dt.datetime.now(dt.UTC).replace(tzinfo=None),
    v['SEATWISE_DEMO_DEVICE_CODE'], v['SEATWISE_DEMO_DEVICE_SECRET']
)), **args)
demo.compose('up', '-d', '--wait', **args)
PY
```

然后打开 `http://127.0.0.1:18082`；隔离演示账号为 `student`、`student2`、`operator`，密码为项目既有演示密码 `demo`。不要把这些演示账号带入生产环境。签到设备凭据仅从本机生成的环境文件读取，不放进截图或报告。初始待签到预约只有当前半小时的窗口；临近半小时时宜等下一周期再初始化，避免准备过程跨过截止时间。

按“已执行的链路”操作，将日期和时段替换为本次夹具中的对应时段；需要验证满员时先查询确认有 48 席被预约，不能仅凭界面文字假定满员。截图中的入队及预置预约部分通过 API 准备；页面联调不覆盖整条链路的纯 UI 自动化。

本次联调结束已通过 operator 接口恢复 `prediction=true`、清理浏览器中的本次会话，并停止独立项目；卷和私有环境文件保留，未删除任何既有演示数据。复现者核对完成后也应恢复自己修改的开关，再仅停止本次项目，不自动删除卷：

```sh
docker compose --env-file tmp/physical-scenarios/.env -p seatwise-scenarios stop
```

## 7. 结论与局限

在上述夹具和运行条件下，六类场景的测试与联调结果符合所述规则：区域签到后不再按旧未签到期限回收；暂离、返回和结算遵循对应时间规则；未来时段候补可在页面内获位并确认；所测预测降级不阻断核心业务。

这些结果有以下适用边界：

- 系统不检测实际坐下、离开或物理空座。
- 候补不通知未打开页面的人，也不支持已开始时段的现场即时补位。
- 合成行为数据的验证不能推及真实学生群体、天气变化或政策响应。
- 释放后的重新使用和实际利用率改善未经验证。
- 一周模型在真实环境中的持续退化监测未经验证。

现场网络中断、未申报暂离、恶意代扫、异常占座和页面长期关闭等情况，仍需人工处置规则或额外能力；本验证未检验这些措施的效果。
