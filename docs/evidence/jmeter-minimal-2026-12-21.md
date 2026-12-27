# JMeter 最小并发与幂等压测报告

> 结论：本次同座位并发互斥、同键创建幂等验证通过。日期：2026-12-21（UTC+08:00）。

## 1. 目标与范围

按最少工作量验证真实 HTTP 写入链路的两个不变式：

1. 100 个不同用户同时预约同一座位、同一时段，只创建一条预约。
2. 同一用户、同一请求体、同一 `Idempotency-Key` 调用 100 次，只执行一次创建，重放首次 HTTP 状态和响应体。

测试经过真实会话认证、限流、Controller、事务、幂等服务和 MySQL。没有修改业务代码、认证或限流配置，没有使用 mock、H2、旧式测试令牌或 `X-Forwarded-For`。

## 2. 环境与数据

| 项目 | 实测配置 |
|---|---|
| 代码基线 | `aeb937ed33073b20607d6e1657f0173033aae060` |
| 操作系统 | Linux x86_64，内核 `7.3.9-1-cachyos` |
| 硬件 | Intel Core i5-11400H，6 核 / 12 线程，内存约 15 GiB |
| 压测器 | Apache JMeter 5.6.3，非 GUI；运行 JDK 为 OpenJDK 21 |
| 后端 | Spring Boot 4.1.1，Temurin JDK 25.0.4，`-Xms256m -Xmx768m`，单实例 |
| 数据库 | 独立 `mysql:8.4` 容器，实际版本 8.4.13；InnoDB，Flyway V1–V35 |
| 访问链路 | 本机 JMeter → `127.0.0.1:47687` 的后端 → 独立 MySQL；不经过 Nginx |
| 隔离 | MySQL 端口只绑定本机，未连接或写入已有业务环境；后端也只监听本机 |
| 业务配置 | 使用迁移后的政策版本 2；未调大连接池、未改变双维度限流；预测调度、汇总调度、预约 worker 关闭 |
| 测试数据 | 101 个独立学生账号，经真实登录接口获取会话；2 个区域，每区 2 个启用座位；开始前预约为 0 条 |
| 预约时段 | `2026-12-22T10:00:00+08:00`，时长 60 分钟 |
| 预热 | 正式采样前调用区域列表 GET 10 次，未单独预热写路径 |

每区保留第二个座位，避免区域配额先满而掩盖同座位冲突。抢座和幂等场景使用不同区域的目标座位。因此本次验证的是**同座位互斥**，不是“区域最后一个剩余配额”的竞争。

数据准备使用隔离库中的演示密码摘要；会话均由真实登录取得，不向业务表预置认证会话。CSV 会话文件和随机数据库凭据只保存在 gitignored 的 `tmp/` 中，不纳入报告或版本控制。

## 3. JMeter 场景

可复用测试计划：[`scripts/jmeter/minimal.jmx`](../../scripts/jmeter/minimal.jmx)。两个线程组依次运行。

### A. 100 用户抢同一座位

- 100 线程，每线程请求 1 次；Synchronizing Timer 等待 100 线程同时释放。
- 每个请求有不同的真实学生会话、不同幂等键，目标座位和时段相同。
- HttpClient4 的 Source address 分别绑定 `127.10.0.1`–`127.10.0.100`，模拟不同来源的客户端。使用真实 socket 源地址，不伪造请求头。
- 每个用户、每个 IP 只发送 1 次预约请求，原有每分钟 10 次限流保持有效。
- 请求：`POST /api/v1/bookings`。
- 预期：恰好 1 个 `201`，99 个 `409` 且错误码为 `SEAT_TAKEN`，目标座位预约和创建事件各 1 条。

### B. 同一请求重放 100 次

- 10 线程 × 10 轮，每轮同步发出 10 个请求，轮间至少等待 65 秒。
- 所有请求使用第 101 个用户的同一个真实会话、`127.10.0.101`、同一幂等键和同一请求体。
- 不放宽限流，因此总执行时间约 10 分钟；这不是“同一用户 100 请求同时到达”。
- 每次断言 `201`、预约 ID、座位及状态正确；跨线程比较完整响应体是否逐字相同。
- 记录 `Idempotent-Replay` 和响应体 SHA-256，完成后检查 1 次首次执行、99 次重放。
- 查库确认只有 1 条预约、1 个创建事件、1 条 CREATE 幂等记录和 1 个结果引用。

JMeter 仅将预期的 `409 SEAT_TAKEN` 视为业务断言通过；401、429、5xx、其他错误码及超时均不被忽略。报告分别列出 HTTP 状态和断言失败，不能将“断言通过率”解读为所有请求均创建成功。

## 4. 实测结果

正式采样时间：**18:08:46.927–18:18:33.712**，共 200 个请求。两个场景均无业务断言失败、429、5xx 或超时。

| 场景 | 请求数 | HTTP 状态 | 断言失败 | 平均 | p95 | p99 | 最大 |
|---|---:|---|---:|---:|---:|---:|---:|
| 100 用户抢同一座位 | 100 | 1 × 201；99 × 409 `SEAT_TAKEN` | 0 | 423.24ms | 672ms | 684ms | 685ms |
| 同键创建重复 100 次 | 100 | 100 × 201，其中 99 次为重放 | 0 | 61.05ms | 127ms | 150ms | 151ms |

- 抢座场景：100 条采样的开始时间跨度仅 **4ms**，JMeter 活跃线程峰值 100；采样覆盖 687ms。只有 1 次预约创建成功，其余为明确的同座位业务冲突。
- 幂等场景：10 线程分 10 批执行，采样覆盖 585.874 秒；恰好 **1 次首次执行、99 次 `Idempotent-Replay: true`**。100 次均返回 `bkg_2`，完整响应体逐字一致，只有 1 个响应体摘要。
- 幂等响应体 SHA-256：`674360460d395f72d1fc2380e75e828144c5cd59e6d3db0cc5051fb7359a5de5`。

本表由 JTL 的 `elapsed` 汇总，分位数采用最近秩法（排序后第 `ceil(n × p)` 个值），不含线程组定时器等待。JMeter HTML 使用插值算法，分位数会有小幅差异，例如抢座 p99 为约 684.99ms。

**性能观察：** 对照 SRS 7.4.1 的 p95 ≤ 300ms、p99 ≤ 800ms，抢座突发的 p95 为 672ms，未达标；p99 在阈值内。此处包含首次写路径开销，且没有持续负载或独占机器条件，不能据此定位瓶颈，也不能宣称整个系统通过性能验收。

## 5. 数据库核验

在 JMeter 全部请求完成后，通过独立库管理连接核验，不仅检查 HTTP 返回值。

```sql
-- 每个场景恰好一条预约。
SELECT s.zone_id, COUNT(*) AS booking_count
FROM booking b JOIN seat s ON s.id = b.seat_id
WHERE s.zone_id IN ('jm_race', 'jm_idem')
GROUP BY s.zone_id;

-- 每个场景恰好一个创建事件。
SELECT s.zone_id, COUNT(*) AS created_event_count
FROM booking_event e
JOIN booking b ON b.id = e.booking_id
JOIN seat s ON s.id = b.seat_id
WHERE s.zone_id IN ('jm_race', 'jm_idem') AND e.event = 'BOOKING_CREATED'
GROUP BY s.zone_id;

-- 第 101 个用户恰好一条 CREATE 幂等记录，只有一个结果引用。
SELECT COUNT(*) AS idempotency_count, COUNT(DISTINCT result_ref) AS result_count
FROM idempotency
WHERE op = 'CREATE' AND business_key LIKE 'jm_101:%';

-- 预约创建不应产生信用结算；本项不验证释放时的记账幂等。
SELECT COUNT(*) AS credit_ledger_count
FROM credit_ledger WHERE user_id LIKE 'jm_%';
```

| 数据库检查 | 预期 | 实测 | 结果 |
|---|---:|---:|---|
| 抢座区域预约数 | 1 | 1 | 通过 |
| 幂等区域预约数 | 1 | 1 | 通过 |
| 抢座创建事件数 | 1 | 1 | 通过 |
| 幂等创建事件数 | 1 | 1 | 通过 |
| 第 101 个用户的 CREATE 幂等记录数 | 1 | 1 | 通过 |
| 该幂等操作的不同结果引用数 | 1 | 1 | 通过 |
| 测试用户信用账本条目数 | 0 | 0 | 通过 |

最终两条预约均为 `PENDING_CHECKIN`。HTTP 精确计数、99 次重放、单一响应体摘要及以上数据库结果均经脚本断言通过。

## 6. 复跑方法与产物

前提：Linux loopback 源地址绑定可用，独立 MySQL 已完成全部迁移，后端仅监听本机；不要直接对生产环境运行。

1. 在全新的隔离库准备两个区域、各两个启用座位、101 个学生账号；目标座位没有现存预约。
2. 使用真实登录取得 101 个 token。登录也有 IP 限流，准备阶段按各自不同的真实源地址登录。
3. 准备外置 CSV，两份文件的表头均为：

   ```csv
   token,source_ip,seat_id,idempotency_key,slot_start,phase
   ```

   - `race.csv`：100 行，不同 token、源地址、幂等键；同一目标座位/时段，`phase=race`。
   - `idempotency.csv`：1 行；第 101 个用户、另一个目标座位、固定键，`phase=idempotency`；JMeter 循环读取这一行。
   - 文件权限设为 `600`；不要提交 token，且不得用同一用户已创建的预约代替全新夹具。

4. 从仓库根目录运行，输出路径必须尚未存在：

   ```bash
   OUT="$PWD/tmp/jmeter-rerun"
   mkdir -p "$OUT"
   chmod 700 "$OUT"
   jmeter -n -t scripts/jmeter/minimal.jmx \
     -Jport="$API_PORT" \
     -Jrace_csv="$RACE_CSV" \
     -Jidempotency_csv="$IDEMPOTENCY_CSV" \
     -Jsample_variables=phase,source_ip,business_code,booking_id,replay,response_sha256 \
     -Jjmeter.save.saveservice.autoflush=true \
     -Jjmeter.save.saveservice.assertion_results_failure_message=true \
     -Jjmeter.save.saveservice.response_data=false \
     -Jjmeter.save.saveservice.samplerData=false \
     -Jjmeter.save.saveservice.requestHeaders=false \
     -Jjmeter.save.saveservice.responseHeaders=false \
     -l "$OUT/results.jtl" -j "$OUT/jmeter.log" \
     -e -o "$OUT/dashboard"
   ```

5. 核对 200 条采样、精确状态分布、99 次重放、单一预约 ID / 响应体摘要，以及第 5 节 SQL。JMeter 进程正常退出本身不是业务验收通过。

本次原始产物位于本地 gitignored 目录 `tmp/jmeter-20261221/`，不将原始数据塞进 `docs/`：

- `dashboard/index.html`：JMeter HTML 报告。
- `results.jtl`：逐请求耗时、HTTP 状态、业务断言及重放信息，不保存请求头或响应体。
- `summary.json`、`database-checks.sql`：汇总和执行过的数据库核验 SQL。
- `console.log`、`jmeter.log`、`api.log`：压测及服务日志。
- `build.log`、`regression.log`：构建与补充回归记录。

原始 `results.jtl` SHA-256：`ceb49d2c4849ba985cfb7ed5a8d8eae5c29ff9709a0d992617b444b5a1eff3ef`。

测试计划 SHA-256：`7fdd1574d4c799ad88789d5b6714ec587ceee841f4c6468d397c59ffd14d3eef`。

## 7. 补充验证与边界

已执行：

```bash
# JAVA_HOME 和 PATH 已指向 JDK 25。
./backend/mvnw -f backend/pom.xml -q -DskipTests package
./backend/mvnw -f backend/pom.xml -q checkstyle:check \
  -Dtest=BookingMysqlConcurrencyTest,BookingIdempotencyMysqlConcurrencyTest,BookingAwayMysqlConcurrencyTest test
```

- 后端构建成功；Checkstyle 与 3 个 MySQL 测试类通过，共 14 tests、0 failures、0 errors、0 skipped。
- JMX XML、线程数和同步定时器配置检查通过，计划中的 Groovy 断言由真实 JMeter 执行验证。
- 单独执行 1 次无效会话负对照：实际返回 401，JMeter 正确记录为断言失败，而非误判成功；该请求不计入正式 200 条采样。
- 补充回归在抢座突发完成后、幂等慢速批次运行期间执行，共享同一台宿主机，但使用其他 Testcontainers 数据库。幂等阶段延迟不是独占机器基准。
- 本次不是持续 20 req/s 容量测试；瞬时突发 RPS 不证明稳定吞吐。HTML 报告的总体 RPS 受幂等场景轮间等待影响，也不用于容量验收。单机本地直连结果不代表经 Nginx 的部署链路或生产容量。
- 未覆盖释放/信用记账、超时 worker、签到、不同客户端键的业务幂等、多实例、故障恢复和长期稳定性；已有单元/集成测试不能冒充这些场景的 JMeter 结果。
- 只报告这一次样本的可观察结果，不据此声称所有并发交错均无问题。

## 8. 结论与清理

**本次范围内的一致性验证通过：100 用户同座位争抢无重复创建；100 次同键请求仅执行一次，99 次重放且首次响应保持不变。** 抢座 p95 未达 300ms 指标，性能验收不能标记为全面通过。

测试结束后已停止独立后端，删除独立 MySQL 容器及其匿名数据卷，并删除包含凭据和会话的临时文件。仅保留报告、非敏感原始采样及核验记录；没有改动业务代码、生产配置或已有运行服务。
