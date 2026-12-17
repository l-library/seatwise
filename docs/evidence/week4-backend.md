# 第四周后端补全与本地 MySQL 验证

日期：2026-12-16。验证对象是本地 Docker 中的 MySQL 8.4，使用独立的
Compose 项目 `seatwise-verify` 和空数据卷，不覆盖原有的本地开发库。

## 已实现

- C1：`GET /api/v1/admin/quota-advice` 只读 D3 expected waste、D1 P90 和当前政策上限，
  输出建议座位数/超发比例；固定 `advisory_only=true`、`applied=false`、`g4_passed=false`。
- `feature_flag`：数据库单行开关，含 `prediction`、`waitlist`、`oversell`、`llm` 四键；
  10 秒读取缓存；PATCH 使用行锁、版本校验和可选 `If-Match`；`oversell/llm`
  本轮不可开启。该方案由 AI 代理选择，**未经人工审查**。
- C3 在线模拟：`simulation_history_log` 存放 KTH 假日志（`source=KTH_FAKE`）；
  `POST /admin/simulations` 对非预置参数执行在线重放，有日志返回 DONE，无日志返回 FAILED。
- C3 归因：`GET /admin/attribution` 读取已存模拟报告，固定
  `method=before_after`、`causal_claim=false`、`source=simulation_report`。
- `/api/v1/health` 在 `prediction` 或 `waitlist` 关闭时返回 DEGRADED 与降级原因。
- 迁移：V23 建立开关/日志表，V24 给应用账号开放聚合容量视图的只读权限。

## 本地 MySQL 实测

```text
Flyway: V1..V24 全部成功；base table=23；view=2
当前政策: policy_version=2, status=ACTIVE, grace_period_minutes=30
预置报告: sim_demo_30_60, status=DONE
KTH 假日志: 8,058 行（2025-05-05..2025-06-02，source=KTH_FAKE）
验证后 simulation_report: 预置报告 + 多次在线验收报告（随重跑增加）
feature_flag: 1 行，初始 prediction=true / waitlist=true / oversell=false / llm=false
```

接口实测：

- `GET /api/v1/health`：200，`status=UP`；关闭预测后变为
  `DEGRADED`、`degraded=["PREDICTION_DISABLED"]`，预测查询返回
  `available=false`、`insufficient_reason="PREDICTION_DISABLED"`；恢复后回到 UP。
- `GET /api/v1/policies/current`：`policy_version=2`，`grace_period_minutes=30`。
- `GET /api/v1/admin/simulations/sim_demo_30_60`：返回预置四项指标报告。
- `POST /api/v1/admin/simulations`（KTH 窗口、候选 45）：400 `VALIDATION_FAILED`；
  不支持的候选宽限期不会生成 DONE 报告。
- `POST /api/v1/admin/simulations`（候选 60、27 天窗口）：202，`status=DONE`；
  `direction_only=true`，在线重放得到 waste 下降 42,675.6 座·分钟。
- `GET /api/v1/admin/attribution?policy_version=2&from=2025-05-05&to=2025-06-02`：
  200，`method=before_after`、`causal_claim=false`、4 行指标。
- `GET /api/v1/admin/quota-advice`：在验证库临时插入 100 个验证座位、D1 P90=0.5、
  D3 expected waste=600 后，返回 `suggested_extra_seats=5`、
  `suggested_oversell_ratio=0.05`、`assumption_only=true`、`g4_passed=false`。

自动化验收脚本：

```text
scripts/accept-week4.ps1
20/20 checks passed（本地验证环境使用 8081 端口和 seatwise-verify-mysql-1；
并验证了原始 prediction=false 时脚本仍能恢复并核对 DEGRADED）
```

脚本检查迁移/表数量、政策 2/30 分钟、demo 报告、feature_flag、KTH 假日志在线重放、
不支持的候选参数 400、C1、归因；会临时关闭 `prediction` 并恢复。

## 自动化检查

```text
backend: 250 tests, 0 failures, 0 errors, 1 skipped
backend checkstyle:check: passed
ML: 34 passed
frontend: 251 passed; pnpm build passed; pnpm check:api passed
```

## 2026-12-17 补充：漂移与真实本地服务

-  drift 按需检测已实现：`GET /api/v1/admin/drift` 接受 OPERATOR，检测滚动 MAE、区域份额代理指标和校历端口；校历端口按 `valid_until` 到期后连续 7 天判定，`valid_until` 有效期内不因 `as_of` 较早误报，响应给出 `expired_days`。只读、不自动回滚。
- 本地 Compose 以当前提交重建并启动（`WEB_PORT=18080`，`MYSQL_PORT=13306`），mysql/api/web 均 healthy。登录 `operator/demo` 调用 `/api/v1/admin/drift` 返回 200：rolling_mae/share_shift 为 `INSUFFICIENT_DATA`，port_health 为 `OK`、`expired_days=0`、`threshold_days=7`、`as_of=2026-12-14`、`valid_until=2027-12-31`。
- 学生登录令牌对真实接口 `/api/v1/zones` 执行 30 秒只读压测：600 请求、0 失败、p95=15.97ms、p99=18.56ms，`passed=true`。仅为本地单路径结果。
- 管理员登录后 GET `sim_demo_30_60` 返回 200、`status=DONE`。
- 后端全量 `./mvnw -q checkstyle:check test`：259 tests, 0 failures, 0 errors, 1 skipped。新增回滚验证测试 `ModelAdminHttpTest.operatorCanRollbackModelPointerToPreviousVersion`，验证切换后可把 ACTIVE 指针切回原模型。
- 自动化验收脚本本次未重新运行；上表的 2026-12-16 独立空库结果仍是历史记录。

## 未包含

- 前端模拟页已按 30→60 调整（2026-12-16 此项先前仍标记为待接入，现已在合并后验证）；C1 建议、归因展示和在线模拟来源说明仍待接入。
- 漂移检测在 2026-12-16 尚不存在，2026-12-17 已补上按需只读检测；LLM 能力、真实性能/完整降级演练仍不在本轮已验收范围。
- KTH 假日志不是真实系统预约日志；模拟报告和归因均不得作为真实用户因果结论。
