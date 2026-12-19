# Seatwise REST API 契约

接口契约的设计源。条款号指向 [SRS.md](SRS.md) 与 [DESIGN.md](DESIGN.md)；机器可读真源为 [openapi.yaml](openapi.yaml)（Apifox 由它导入同步，前端类型由它生成），实现与 `docs/openapi.yaml` 跟本文同步改，同一 PR 落地；从 Apifox 重导出后需先跑 `python3 scripts/normalize-openapi.py` 归一化，再跑 `pnpm gen:api`。

排期与模块归属见 [../PLAN.md](../PLAN.md)：身份与预约接口在第一、二周，预测在第三周，政策模拟与开关在第四周。

## 1 通用约定

### 1.1 基址与版本

- 基址 `/api/v1`，只走 HTTPS。
- 破坏性变更发 `/api/v2`，旧版本保留一个学期。新增可选字段、新增枚举值不算破坏性变更，客户端遇到未知枚举按「其他」处理。

### 1.2 认证与角色

`Authorization: Bearer <access_token>`，令牌有效期 8 小时，失效返回 401，客户端重新登录。

| 角色 | 代号 | 能做什么 |
|---|---|---|
| 学生 | `STUDENT` | 找座、预约、签到、暂离、释放、候补、查看本人信用与申诉 |
| 场馆管理员 | `ADMIN` | 区域与座位维护、政策版本、申诉处理、看板与报表、强制释放、政策模拟 |
| 运维 | `OPERATOR` | 模型版本、漂移告警、三元开关、降级演练；不碰业务数据 |

越权返回 403 并写审计（7.2.1）。路径里不出现用户 id，一律取当前会话身份，这是 7.6.4「不得输出他人预约」在契约层的落点。

### 1.3 时间与时段

- 时间一律 RFC 3339 带偏移，如 `2026-11-23T10:00:00+08:00`；日期用 `2026-11-23`。
- `slot_start` 对齐 30 分钟，`duration_minutes` 为 30 的整数倍。
- 服务端以 `Asia/Shanghai` 计算，客户端时区不同不影响结果；同一时刻的不同偏移写法等价。
- 服务端以 UTC 存储时间。V1 每个区域只支持同一上海日内的营业配置，且必须 `open_from < open_to`；`open_from == open_to` 或反序无效，不支持通宵/跨日营业区域。新预约的 `[slot_start, slot_start + duration_minutes)` 必须整体落在该区域同一上海日的营业区间内：`slot_start >= open_from` 且 `slot_start + duration_minutes <= open_to`。`end == open_to` 允许；`start == open_to` 在正时长下自然不成立。
- 历史数据可能包含跨上海日界的记录；每日累计（如 `max_booking_minutes.daily`）仍按上海日界对既有记录做重叠剪裁后累计，该剪裁对跨日记录仍正确。既有记录的读取、取消、释放与结算不受本节新预约准入判定限制。

### 1.4 分页与筛选

`?page=0&size=20`，`size` 上限 100。列表响应统一为：

```json
{ "items": [], "page": 0, "size": 20, "total": 137 }
```

时间区间用 `from` 与 `to`（含 `from`，不含 `to`）。多余的未知查询参数忽略，未知枚举值返回 400。

### 1.5 错误格式

错误体是 `application/problem+json`（RFC 9457），在标准字段上增加 `code` 与 `trace_id`：

```json
{
  "type": "https://seatwise.local/problems/seat-taken",
  "title": "该座位刚被占用",
  "status": 409,
  "code": "SEAT_TAKEN",
  "detail": "座位 st_17 在 2026-11-23T10:00:00+08:00 起 120 分钟内已被预约",
  "trace_id": "4b1c9f2e8a7d"
}
```

`detail` 给人看，`code` 给程序判断，两者都要有。错误码表：

| code | HTTP | 触发 | 额外字段 |
|---|---|---|---|
| `VALIDATION_FAILED` | 400 | 字段缺失、格式错、未知枚举 | `errors[]`：`{field, message}` |
| `POLICY_PARAM_OUT_OF_RANGE` | 400 | 政策参数越界（宽限期 5～60 分钟这类取值域） | `errors[]` |
| `CONFIRMATION_REQUIRED` | 400 | 高风险变更没带二次确认 | — |
| `UNAUTHENTICATED` | 401 | 无令牌或令牌过期 | — |
| `FORBIDDEN` | 403 | 角色不够、访问他人资源 | — |
| `NOT_FOUND` | 404 | 资源不存在 | — |
| `SEAT_TAKEN` | 409 | 座位时段与已有活动预约重叠 | `alternatives[]`，≤ 3 个完整座位对象 |
| `BOOKING_STATE_CONFLICT` | 409 | 当前状态不允许该迁移 | `current_state` |
| `CHECK_IN_TOO_EARLY` | 409 | 尚未到预约开始时间 | — |
| `IDEMPOTENCY_RESULT_UNAVAILABLE` | 409 | 迁移前 legacy 幂等记录缺少首次结果 snapshot，首次结果不可恢复；原操作可能已发生 | — |
| `RULE_VIOLATION` | 409 | 信用、时长、配额、闭馆等业务规则 | `violations[]`：`{code, message}` |
| `SEAT_CODE_INVALID` | 409 | 签到码签名不符或过期 | — |
| `WAITLIST_FULL` | 409 | 候补队列已满 | — |
| `WAITLIST_ALREADY_JOINED` | 409 | 已加入该区域时段的候补队列 | — |
| `APPEAL_ALREADY_OPEN` | 409 | 同一账本条目已有未结申诉 | `appeal_id` |
| `ACCOUNT_LOCKED` | 423 | 连续登录失败被锁定 | `retry_after_seconds` |
| `RATE_LIMITED` | 429 | 触发限流 | `Retry-After` 响应头（整数秒） |
| `INTERNAL` | 500 | 未预期错误 | — |
| `SERVICE_UNAVAILABLE` | 503 | 数据库不可用、工件缺失 | — |

`RULE_VIOLATION` 的 `violations[].code` 取 `CREDIT_TOO_LOW`、`DURATION_EXCEEDED`、`DAILY_LIMIT_EXCEEDED`、`ACTIVE_BOOKING_EXISTS`、`QUOTA_FULL`、`SEAT_NOT_AVAILABLE`、`FEATURE_DISABLED`、`SLOT_EXPIRED`、`ZONE_CLOSED`。其中 `SLOT_EXPIRED` 表示请求时段起点已早于服务端当前时刻（`slot_start < now`），`ZONE_CLOSED` 表示区域在请求时段闭馆或未开放；两者仍是 `RULE_VIOLATION` 的子码，不新增顶层错误码。

### 1.6 幂等与重放

预约、签到、暂离、返回、释放、取消、管理员强制释放、候补确认与信用扣分全部幂等（7.3.1）。客户端每次写请求带 `Idempotency-Key: <UUID v7>`；服务端以 `(业务键, op, version)` 落唯一索引，`Idempotency-Key` 只用于客户端重试去重。

重放不发新副作用，返回首次的状态码与响应体，并加响应头 `Idempotent-Replay: true`；该响应头只在真实首次 snapshot 重放时设置，legacy 409 与 500 不设置。

`AWAY` 与 `RETURN` 的 version 由 `policy_version:anchor_event_id` 组成：`AWAY` 锚最近一次 `STATE_IN_USE` 事件（签到或返回），`RETURN` 锚最近一次 `STATE_AWAY` 事件；锚点确定、幂等 claim、迁移与 snapshot 写入在同一 booking 行锁事务内完成。其余一次性写操作的业务键、op、policy_version 三元组与结算幂等键不变。

同一 `Idempotency-Key` 必须匹配首次已校验归一化的 actor/op/资源/实质 body 指纹；异 actor 保持 403（不泄漏原 snapshot），同 actor 改资源/op/`seat_code`/duration/force reason/activate reason 等返回 400 `VALIDATION_FAILED`，均不重放、不产生新副作用。纯 raw JSON 空白/未知字段不进入指纹，RFC3339 同一 instant 等价；`reason`/`seat_code` 沿用既有校验规范，不额外 trim 或新增产品规则；无 body 端点仍保护 actor/op/资源。指纹只属于 client alias：同一 key 跨后续轮次仍匹配原指纹并返回首次 snapshot，不用当前可变状态/锚作指纹；不同 key 命中同一 business 事件时仍返回原 snapshot，不与另一 alias 的指纹比较；不同 key 只能按当前轮次锚点匹配同事件重放，或作为下一合法轮次的新意图；每个新 alias 保存自己的首次请求身份指纹。调用者必须跨重试保留 key，迟到且换 key 的请求无法猜测旧意图，本文不承诺这种跨轮次支持。

指纹字段：`CREATE` = actor/op/seatId/startInstant/duration；`CHECK_IN` = actor/op/bookingId/seat_code；`AWAY`、`RETURN`、`CHECK_OUT`、`USER_CANCEL` = actor/op/bookingId；`FORCED_RELEASE` = actor/op/bookingId/reason/confirmed=true；`CONFIRM` = actor/op/entryId；`ACTIVATE` = actor/op/policyVersion/reason/true。

真正 legacy 缺 snapshot 先返回 409 `IDEMPOTENCY_RESULT_UNAVAILABLE`：历史首次结果不可恢复，原操作可能已发生；不重执行、不删除数据、不伪造首次结果或历史指纹，响应不设 `Idempotent-Replay`。前端应提示核对记录/联系管理员，不要自动换 key 重试。非 legacy 新 alias 的空指纹是 500 不变量，不是放行；新写入记录缺少 snapshot 属服务端 `INTERNAL_ERROR` 不变量破坏，对外仍用现有 500 `INTERNAL`（不新增诊断码），不设 `Idempotent-Replay`、不产生新副作用、不得 fallback 到 legacy 处理。

| 端点 / 场景 | 业务键 | op | version |
|---|---|---|---|
| `POST /bookings` | `user_id:seat_id:slot_start`（`slot_start` 归一到 UTC） | `CREATE` | `policy_version` |
| `POST /bookings/{booking_id}/check-in` | `booking_id` | `CHECK_IN` | `policy_version` |
| `POST /bookings/{booking_id}/away` | `booking_id` | `AWAY` | `policy_version:anchor_event_id`（锚最近 `STATE_IN_USE`） |
| `POST /bookings/{booking_id}/return` | `booking_id` | `RETURN` | `policy_version:anchor_event_id`（锚最近 `STATE_AWAY`） |
| `POST /bookings/{booking_id}/release` | `booking_id` | `CHECK_OUT` | `policy_version` |
| `POST /bookings/{booking_id}/cancel` | `booking_id` | `USER_CANCEL` | `policy_version` |
| `POST /admin/bookings/{booking_id}/force-release` | `booking_id` | `FORCED_RELEASE` | `policy_version` |
| `POST /waitlist/{entry_id}/confirm` | `entry_id` | `CONFIRM` | `policy_version` |
| `POST /policies/{version}/activate` | `Idempotency-Key` | `ACTIVATE` | 目标版本号 |

`POST /policies/{version}/activate` 是特例：回滚需要再次激活同一版本，所以业务键取客户端的 `Idempotency-Key`，目标版本号放进 version 维度；同一个 key 重复提交视为重试，换 key 就是一次新的生效动作。

`worker` 产生的超时释放与扣分不写幂等表：信用账本以 `idempotency_key = booking_id:reason:policy_version` 的唯一索引去重，且只在分值变化非 0 时追加。候补自动补位记录 `(entry_id, WAITLIST_OFFER, policy_version)`，结果指向生成的预约。

`POST /bookings` 的 409 `SEAT_TAKEN` 不缓存为幂等结果：冲突不是终态，客户端可以马上换座位重试。

### 1.7 限流

| 端点 | 限额 | 说明 |
|---|---|---|
| `POST /auth/login` | 5 次/分钟/IP，连续失败 5 次锁 15 分钟 | 7.2.1 |
| `POST /bookings`、`POST /bookings/{id}/check-in` | 用户 10 次/分钟 且 IP 10 次/分钟 | 7.2.2，两个独立桶，见下 |
| 预测查询（`find-seat-probability`、`alternatives`、`occupancy-timeline`） | 60 次/分钟/用户 | 批量预计算兜底 |
| 其余 | 120 次/分钟/用户 | — |

`POST /bookings` 与 `POST /bookings/{id}/check-in` 共用同一组用户桶和 IP 桶：用户维度按当前用户、IP 维度按客户端 IP 分别计数，每个维度 10 次/分钟；任一维度第 11 次请求返回 429 `RATE_LIMITED`。失败请求、重试请求以及返回 429 的请求本身都计数。

用户桶与 IP 桶在同一个 `REQUIRES_NEW`、`READ_COMMITTED` 事务内按 user → ip 顺序计数与读取判定，独立于随后的业务事务。已有桶直接 `UPDATE hits = hits + 1`，不存在才 `INSERT`；并发首插撞键或死锁时回滚整个计数事务后重试，最多尝试 3 次，避免重复计数。认证失败（缺失或非法 token 返回 401）没有有效 userId 时，IP 桶仍计数并参与限流；IP 未超限时保持原 401，认证失败不豁免 IP 限流。

窗口为固定窗口：按 Unix epoch（UTC）对齐的 60 秒窗口计数，不使用滑动窗口。计数落 MySQL，以原子操作跨实例共享，不依赖进程内计数。

- 限流在业务事务之外执行；429 不占用预约、信用账本或幂等键。
- 每次计数事务提交后，当前请求另起独立事务执行 `DELETE ... WHERE expires_at <= 当前 epochSecond LIMIT 2000`，`expires_at` 有索引；不保留本地计数器、不跑 cron。无流量时旧行留待下一次请求清理；清理失败只记 warn，不取消已提交的计数。
- IP 维度限流只取服务端 socket 直连的 `remoteAddr`；仓库当前没有可信代理支持，任意 `X-Forwarded-For` 均不信任。部署若加反向代理，所有请求会共享代理 IP 桶；可信代理链尚未实现/验证，部署前需独立配置和验证，不能表述为“显式配置后本实现自动按代理链取 IP”。

### 1.8 降级时的响应

关闭模型或端口后接口不报 5xx，改用可判定的空值，页面据此隐藏数字（7.3.4、DESIGN 8.7）。

| 关闭项 | 受影响端点 | 响应 |
|---|---|---|
| 预测全关（`feature_flag.prediction=false`） | 三个预测端点、看板的预测列 | 200，`available: false`，`insufficient_reason: "PREDICTION_DISABLED"` |
| 校历端口失联 ≥ 7 天 | 同上 | `available: false`，`insufficient_reason: "COVERAGE_INSUFFICIENT"` |
| 工件回滚中 | 同上 | `available: false`，`insufficient_reason: "MODEL_UNAVAILABLE"` |
| 候补关闭 | `POST /waitlist` | 409 `RULE_VIOLATION`，`violations[0].code = FEATURE_DISABLED` |
| 超额准入关闭 | `GET /zones/{id}/seats` 的 `quota` 字段、`POST /bookings` | `quota` 为 1.0；区域达到座位容量后返回 `QUOTA_FULL` |

`available: false` 时六个口径字段照常返回，`probability` 为 `null`。`coverage < 0.90` 同样不得展示预测数字；如果 D1 的 24 个历史半小时不完整（包括因 5 人隐私门槛被过滤），批处理不刷新 `feature_as_of`，查询返回 `NOT_READY`，不得把缺失历史当作 0 占用。当前 active 版本的发布闸门未通过时也返回 `MODEL_UNAVAILABLE`，不展示数字。

第三周实现口径：D2 返回到场时点的找座成功概率；30/60/120 等 `duration_minutes` 是预约/查询长度，不再将多个半小时 D2 概率相乘。步行距离来自部署配置的近似值，未配置距离的区域不进入候选。模型版本列表与切换接口按模型族维护生效指针；训练仍由离线 `ml` 流程执行。当前生效候选为 `*-2026w51`，每个族另有 `*-2026w51-persistence` 对比版本用于版本切换验收。

## 2 端点总表

| 方法 | 路径 | 角色 | 用例 | 周 |
|---|---|---|---|---|
| POST | `/auth/login` | 公开 | UC-16 | 1 |
| POST | `/auth/logout` | 全部 | UC-16 | 1 |
| GET | `/auth/me` | 全部 | UC-16 | 1 |
| GET | `/admin/users` | 管理员 | UC-16 | 5 |
| POST | `/admin/users` | 管理员 | UC-16 | 5 |
| PATCH | `/admin/users/{user_id}` | 管理员 | UC-16 | 5 |
| GET | `/zones` | 学生、管理员 | UC-01 | 1 |
| GET | `/zones/{zone_id}/seats` | 学生 | UC-01/02 | 2 |
| GET | `/zones/{zone_id}/find-seat-probability` | 学生 | UC-01 | 3 |
| GET | `/zones/{zone_id}/alternatives` | 学生 | UC-09 | 3 |
| GET | `/zones/{zone_id}/occupancy-timeline` | 学生 | UC-01 | 3 |
| GET | `/zones/{zone_id}/long-horizon-forecast` | 学生 | UC-01 | 5 |
| POST | `/bookings` | 学生 | UC-02 | 2 |
| GET | `/bookings` | 学生 | UC-08 | 2 |
| GET | `/bookings/{booking_id}` | 学生（本人）、管理员 | UC-03/08 | 2 |
| POST | `/bookings/{booking_id}/check-in` | 学生 | UC-03 | 2 |
| POST | `/bookings/{booking_id}/away` | 学生 | UC-04 | 2 |
| POST | `/bookings/{booking_id}/return` | 学生 | UC-04 | 2 |
| POST | `/bookings/{booking_id}/release` | 学生 | UC-05 | 2 |
| POST | `/bookings/{booking_id}/cancel` | 学生 | UC-02 | 2 |
| POST | `/waitlist` | 学生 | UC-18 | 2 |
| GET | `/waitlist` | 学生 | UC-18 | 2 |
| DELETE | `/waitlist/{entry_id}` | 学生 | UC-18 | 2 |
| POST | `/waitlist/{entry_id}/confirm` | 学生 | UC-18 | 2 |
| GET | `/credit/account` | 学生 | UC-07 | 2 |
| GET | `/credit/ledger` | 学生 | UC-07 | 2 |
| GET | `/credit/rules` | 学生、管理员 | UC-07 | 2 |
| POST | `/appeals` | 学生 | UC-07 | 2 |
| GET | `/appeals` | 学生 | UC-07 | 2 |
| GET | `/appeals/{appeal_id}` | 学生（本人）、管理员 | UC-07/13 | 2 |
| GET | `/notifications` | 学生 | UC-03/18 | 4 |
| POST | `/notifications/{notification_id}/read` | 学生 | — | 4 |
| GET | `/policies/current` | 全部 | UC-12 | 2 |
| GET | `/policies` | 管理员、运维 | UC-12 | 2 |
| GET | `/policies/{version}` | 管理员、运维 | UC-12 | 2 |
| POST | `/policies` | 管理员 | UC-12 | 2 |
| POST | `/policies/{version}/activate` | 管理员 | UC-12 | 2 |
| GET | `/admin/overview` | 管理员 | UC-11 | 2 |
| GET | `/admin/reports/{report_key}` | 管理员 | UC-11 | 2 |
| GET | `/admin/bookings` | 管理员 | UC-10/11 | 2 |
| POST | `/admin/bookings/{booking_id}/force-release` | 管理员 | UC-10 | 2 |
| POST | `/admin/zones` | 管理员 | UC-10 | 2 |
| PATCH | `/admin/zones/{zone_id}` | 管理员 | UC-10 | 2 |
| POST | `/admin/zones/{zone_id}/seats/import` | 管理员 | UC-10 | 2 |
| PATCH | `/admin/seats/{seat_id}` | 管理员 | UC-10 | 2 |
| POST | `/admin/zones/{zone_id}/closures` | 管理员 | UC-10 | 2 |
| GET | `/admin/appeals` | 管理员 | UC-13 | 2 |
| POST | `/admin/appeals/{appeal_id}/decision` | 管理员 | UC-13 | 2 |
| POST | `/admin/simulations` | 管理员 | UC-14 | 4 |
| GET | `/admin/simulations/{simulation_id}` | 管理员 | UC-14 | 4 |
| GET | `/admin/attribution` | 管理员 | UC-14 | 4 |
| GET | `/admin/quota-advice` | 管理员、运维 | UC-12 | 4 |
| GET | `/admin/models` | 运维、管理员 | UC-15 | 3 |
| POST | `/admin/models/{model_version}/activate` | 运维 | UC-15 | 3 |
| GET | `/admin/drift` | 运维 | UC-15 | 4 |
| GET | `/admin/flags` | 运维 | UC-15 | 4 |
| PATCH | `/admin/flags` | 运维 | UC-15 | 4 |
| GET | `/health` | 公开 | — | 1 |

## 3 端点详情

### 3.1 身份

`POST /auth/login`，请求 `{"username": "u2023011", "password": "..."}`，返回 200：

```json
{
  "access_token": "eyJhbGciOi...",
  "expires_at": "2026-11-23T18:00:00+08:00",
  "role": "STUDENT",
  "user": { "id": "us_1042", "display_name": "李同学", "credit_score": 92 }
}
```

演示环境用本地账号，`IdentityProviderPort` 后续换 CAS 或 OAuth（DESIGN 7.4）。`GET /auth/me` 返回 `user` 与 `role`。

管理员用户管理（SRS 7.2.1）：
- `GET /admin/users?page=0&size=20` 返回 `{items, page, size, total}`，每项仅含 `id / username / display_name / role / enabled`。
- `POST /admin/users` 接受 `{username, display_name, password}`，返回 201；只创建默认启用的学生，账号限 1–64 位字母、数字、点、下划线或连字符，去首尾空格并转小写，重复账号返回 400 `VALIDATION_FAILED`。展示名为去首尾空格后的 1–100 字符，初始密码为 12–200 字符且不能全为空白。
- `PATCH /admin/users/{user_id}` 接受 `{enabled, reason}`，理由为去首尾空格后的 1–500 字符，返回 200。停用撤销全部会话并拒绝登录，不改预约、候补和信用；启用不恢复旧会话或清除失败锁定。禁止停用自己或最后一个启用管理员，返回 400 `VALIDATION_FAILED`。
- 两个写接口必须携带 UUID v7 `Idempotency-Key`，同键同内容重试返回首次响应快照，改动内容返回 400、换操作者返回 403；审计不写密码或摘要。不提供删除、角色修改或密码重置。

### 3.2 找座与预测

`GET /zones?date=2026-11-23` 返回区域列表与当日开放时段、座位总数、当前可用数。

`GET /zones/{zone_id}/seats?slot_start=2026-11-23T10:00:00%2B08:00&duration_minutes=120` 返回座位图。只回座位编号与状态，不回他人预约信息：

```json
{
  "zone": { "id": "zn_east", "name": "东区" },
  "slot": { "start": "2026-11-23T10:00:00+08:00", "end": "2026-11-23T12:00:00+08:00" },
  "quota": 1.0,
  "seats": [
    { "id": "st_17", "label": "E2-17", "status": "AVAILABLE" },
    { "id": "st_18", "label": "E2-18", "status": "BOOKED" },
    { "id": "st_19", "label": "E2-19", "status": "CLOSED" }
  ]
}
```

`status` 取 `AVAILABLE`、`BOOKED`（含暂离）、`CLOSED`（闭馆或停用）。超额准入放开时 `quota` 大于 1.0，座位状态不变。

`GET /zones/{zone_id}/find-seat-probability?slot_start=...&duration_minutes=30`，D2 的输出必须带齐 7.1.4 的六项：

```json
{
  "zone": { "id": "zn_east", "name": "东区" },
  "slot": { "start": "2026-11-23T10:00:00+08:00", "end": "2026-11-23T10:30:00+08:00" },
  "feature_as_of": "2026-11-23T09:45:00+08:00",
  "model_version": "d2-2026w51",
  "band": "HIGH",
  "coverage": 0.94,
  "available": true,
  "probability": 0.71,
  "proxy_metric": true,
  "context": { "data_sources": ["区域聚合占用信号", "开放日历"], "assumptions": "仅在当前开放安排与聚合覆盖持续有效时提供参考，不保证有座。" },
  "insufficient_reason": null
}
```

`context.data_sources` 与 `context.assumptions` 必填，说明聚合数据来源及假设，不得包含个人身份或他人预约。B2 缺真实标签时须声明假设区间来自离线配置，而不是实测。`band` 取 `LOW`、`MEDIUM`、`HIGH`，G2 未通过时只给 `band`，`probability` 为 `null`。`proxy_metric: true` 表示这个概率吃的特征里有 WiFi 或门禁推断值（R12），界面要标「估算」。

`GET /zones/{zone_id}/alternatives?slot_start=...&duration_minutes=30&limit=3` 返回 ≤ 3 个候选区域，每个带概率、步行距离与一句依据（C2）：

```json
{
  "items": [
    {
      "zone": { "id": "zn_north", "name": "北区" },
      "slot": { "start": "2026-11-23T10:00:00+08:00", "end": "2026-11-23T10:30:00+08:00" },
      "feature_as_of": "2026-11-23T09:45:00+08:00",
      "model_version": "d2-2026w51",
      "band": "MEDIUM",
      "coverage": 0.91,
      "available": true,
      "probability": 0.55,
      "proxy_metric": true,
      "context": { "data_sources": ["区域聚合占用信号"], "assumptions": "开放安排不变；仅作找座参考。" },
      "walking_minutes": 6,
      "reason": "北区同一时段历史占用低 12 个百分点"
    }
  ]
}
```

`GET /zones/{zone_id}/occupancy-timeline?from=...&to=...` 返回 30 分钟粒度的 D1 区域占用轨迹，含 `proxy_metric`、`context` 与 `series[]`。每个点返回 D1 占用 `p50`、`p90` 和 `band`；`band` 表示占用分档，不能冒充 D2 找座成功率，也不能推断单座状态。旧的 `series.probability` 字段已废弃，固定为 null；未来两小时的 D2 趋势按每个半小时分别查询 `find-seat-probability`，每个结果独立校验六项口径。

`GET /zones/{zone_id}/long-horizon-forecast?from=2025-06-03&days=7&granularity=hour` 是系统设计演示路径，不是重新训练的长期占用模型。它调用已导出的 B3-7D ONNX 一次，由模型内部的 7 天自回归 rollout 输出每天相对锚点前 28 天平均日需求的 P50/P90 比例；再把比例乘到 KTH `simulation_history_log` 中过去 28 天同一时钟小时的平均/P90 占用基线，得到长期占用 P50/P90；最后把长期占用交给当前 D2 做代理“找座概率”。`from` 省略时使用最新日需求数据的次日；提供 `from` 时锚点是它的前一天；`days` 取 1～7。每个 `series` 点带 `slot_start`、`p50`/`p90`、`find_seat_probability`、`band` 及 KTH 基线值；响应固定带 `proxy_metric=true`、`demand_model_version`、`find_seat_model_version`、`anchor_date`、`anchor_mean_demand`、`target_start`、`coverage` 与 `data_notes`，`available=false` 时不返回数字。

该路径依赖 `daily_demand_history`（B3 日需求历史）与 KTH 4 周演示占用；两者没有真实日期重叠，只用“同一时钟小时”连接，属于跨数据集 ratio transfer。当前 D2 未按长期占用重训，所以 `find_seat_probability` 只能作为演示映射，不能作为实际长期找座精度。

### 3.3 预约与使用

`POST /bookings`，`Idempotency-Key` 必填。服务端以同一个 `now`（`Asia/Shanghai`）严格校验时段起点：`slot_start >= now` 才受理；已开始的当前半小时（`slot_start < now`）返回 409 `RULE_VIOLATION`/`SLOT_EXPIRED`，宽限期不放行：

```json
{ "seat_id": "st_17", "slot_start": "2026-11-23T10:00:00+08:00", "duration_minutes": 120 }
```

201 加 `Location: /api/v1/bookings/bkg_1`：

```json
{
  "id": "bkg_1",
  "zone": { "id": "zn_east", "name": "东区" },
  "seat": { "id": "st_17", "label": "E2-17" },
  "slot": { "start": "2026-11-23T10:00:00+08:00", "end": "2026-11-23T12:00:00+08:00" },
  "state": "PENDING_CHECKIN",
  "settle_reason": null,
  "release_reason": null,
  "grace_period_minutes": 30,
  "check_in_deadline": "2026-11-23T10:30:00+08:00",
  "policy_version": 2,
  "created_at": "2026-11-23T09:41:12+08:00",
  "actions": { "can_check_in": true, "can_away": false, "can_release": false, "can_cancel": true }
}
```

冲突走 409 `SEAT_TAKEN`，`alternatives[]` 最多给 3 个完整座位对象，服务端已经换过座位校验，客户端不用重算。配额已满走 409 `RULE_VIOLATION`，`QUOTA_FULL`，响应加 `suggested_slots[]`：候选 `start` 与请求 `slot_start` 在同一 `Asia/Shanghai` 日期，候选 `start` 不早于当前时刻，整个 `[start, start + duration_minutes)` 落在该区域同一上海日的合法营业区间内（`open_from < open_to`）且通过座位可用性校验，最多 3 条；不承诺通宵/跨日候选。

`actions` 由状态机推导，客户端不自己判断状态能不能点。签到、暂离、返回、释放、取消都返回同一个预约对象，避免客户端拼装；变化的只有 `state`、`settle_reason`、`release_reason`、时间戳与 `actions`。

| 端点 | 允许的当前状态 | 目标状态 | settle_reason |
|---|---|---|---|
| `check-in` | `PENDING_CHECKIN` | `IN_USE` | — |
| `away` | `IN_USE` | `AWAY` | — |
| `return` | `AWAY` | `IN_USE` | — |
| `release` | `IN_USE`、`AWAY` | `FINISHED` | `CHECK_OUT` |
| `cancel` | `PENDING_CHECKIN` | `CANCELLED` | `USER_CANCEL` |
| `/admin/bookings/{id}/force-release` | `PENDING_CHECKIN`、`IN_USE`、`AWAY` | `FINISHED` | `FORCED_RELEASE` |

状态不符返回 409 `BOOKING_STATE_CONFLICT`，带 `current_state`。签到请求体是 `{"seat_code": "eyJ...sig"}`，服务端校验当前时刻已到达 `slot.start`、未超过 `check_in_deadline`、签名、有效期与座位一致：早到返回 409 `CHECK_IN_TOO_EARLY`，其余不符返回 409 `SEAT_CODE_INVALID`（7.2.2）。管理员强制释放要带 `{"reason": "设备维修", "confirm": true}`，理由写入预约的 `release_reason` 并连同操作者进审计；其余释放原因的 `release_reason` 为 null。

`worker` 自己产生的迁移没有对外端点：`PENDING_CHECKIN → NO_SHOW`（`NO_SHOW`，UC-06）、`AWAY → FINISHED`（`AWAY_TIMEOUT` 或到时段终点时 `SESSION_END`）与 `IN_USE → FINISHED`（`SESSION_END`）。定时任务只在配置 `seatwise.booking.worker.enabled=true` 时启用，避免 API 实例重复运行 worker。

### 3.4 候补

`POST /waitlist`，请求 `{"zone_id": "east", "slot_start": "...", "duration_minutes": 120}`，201 返回 `{id, zone, slot, priority, enqueued_at, status, expires_at}`。预约与候补公开 ID 使用 `bkg_<数字>`、`st_<数字>`、`wl_<数字>`。`status` 取 `WAITING`、`OFFERED`、`CONFIRMED`、`EXPIRED`、`CANCELLED`。候补不锁座，`priority` 由 `credit_priority_tiers` 与入队时间决定，不接受手工插队。

座位释放时服务端取队首生成待确认预约，`POST /waitlist/{entry_id}/confirm` 在 `expires_at` 之前调用才有效；超时未确认，服务端顺延下一位，再调返回 409 `BOOKING_STATE_CONFLICT`。

### 3.5 信用与申诉

`GET /credit/account` 返回派生值，没有写入口（7.2.6）：

```json
{ "score": 92, "tier": "NORMAL", "window_days": 180, "next_tier_score": 95, "updated_at": "2026-11-22T20:00:00+08:00" }
```

`GET /credit/ledger?page=0&size=20`：

```json
{
  "items": [
    {
      "id": "cle_5531",
      "occurred_at": "2026-11-19T10:16:00+08:00",
      "rule_code": "R_NO_SHOW",
      "reason_code": "NO_SHOW",
      "delta": -5,
      "score_after": 87,
      "booking_id": "bkg_2",
      "policy_version": 12,
"description": "超过宽限期 30 分钟未签到",
      "reversal_of": null,
      "appealable": true
    }
  ],
  "page": 0, "size": 20, "total": 31
}
```

申诉只针对账本条目：`POST /appeals` 请求 `{"ledger_entry_id": "cle_5531", "reason_type": "SYSTEM_ERROR", "description": "..."}`，`reason_type` 取 `SYSTEM_ERROR`、`EXEMPTION`、`OTHER`。201 返回工单，同一账本条目已有未结申诉时返回 409 `APPEAL_ALREADY_OPEN`。

只有本人或有权管理员读取 `GET /appeals/{appeal_id}` 时可获得可选 `evidence`（事件时间、理由码、实际记账值、政策版本、可选说明及历史 `rule_snapshot`）。事件时的规则快照按账本记录的 `policy_version` 取历史版本；旧工单缺少政策版本或快照时，对应字段为 `null` 并在界面明示缺失，不以当前规则替代。

管理员裁决 `POST /admin/appeals/{appeal_id}/decision`，请求 `{"decision": "REVERSE", "reply": "...", "confirm": true}`。`REVERSE` 追加一条冲正账本条目，不修改原条目；`REJECT` 只关闭工单。两者都留操作者与时间。

### 3.6 政策

`GET /policies/current` 返回生效版本。学生只看到 `public_params`（宽限期、单次/当日时长上限、预约信用门槛与计分规则分值），不返回顶层 `params`；管理员与运维另可看到全量 `params`。`public_params.credit_rule_deltas` 返回本响应政策版本的完整五条生效分值，未配置的规则使用默认值，0 和正值保留，与同一政策版本的 `GET /credit/rules` 分值一致；不再次查询生效版本来拼接分值：

```json
{
  "policy_version": 12,
  "effective_at": "2026-11-20T00:00:00+08:00",
  "effective_by": "us_2001",
  "params": {
    "grace_period_minutes": 30,
    "away_timeout_minutes": 30,
    "max_booking_minutes": { "single": 240, "daily": 480 },
    "credit_threshold": 60,
    "oversell_ratio_max": 0.05,
    "waitlist_capacity_per_slot": 20,
    "waitlist_confirm_timeout_minutes": 10,
    "credit_priority_tiers": [
      { "min_score": 95, "advance_booking_hours": 72 },
      { "min_score": 85, "advance_booking_hours": 48 }
    ],
    "peak_rotation_interval_minutes": 120
  },
  "public_params": {
    "grace_period_minutes": 30,
    "max_booking_minutes": { "single": 240, "daily": 480 },
    "credit_threshold": 60,
    "credit_rule_deltas": {
      "R_NO_SHOW": -5,
      "R_AWAY_TIMEOUT": -2,
      "R_CHECK_OUT": 1,
      "R_SESSION_END": 0,
      "R_USER_CANCEL": 0
    }
  }
}
```

`POST /policies` 建草稿版本，请求 `{"params": {...}, "reason": "..."}`，`params` 可以只带要改的键，其余继承当前生效版本，201 返回 `{"policy_version": 13, "status": "DRAFT"}`，此时不生效。

草稿还可用 `params.credit_rule_deltas` 提交变化的规则 code 与整数分值。code 取自 `GET /credit/rules`；未提交的规则继承当前生效值。草稿不改变生效规则，激活或回滚才切换。

`POST /policies/{version}/activate` 才是生效动作，请求 `{"reason": "...", "confirm": true}`。缺 `confirm` 返回 400 `CONFIRMATION_REQUIRED`（7.2.3），成功返回 `{"policy_version": 13, "status": "ACTIVE", "effective_at": "..."}`。回滚就是把旧版本再 activate 一次，生效指针移动，历史版本只读（ADR-5）。`GET /policies/{version}` 返回该版本的参数与元数据。

### 3.7 管理端

`GET /admin/overview?zone_id=zn_east&from=...&to=...` 返回看板卡片。每个指标带单位、口径版本与 `coverage`，口径与 BG1–BG5 一致（7.4.4）：

```json
{
  "window": { "from": "2026-11-16", "to": "2026-11-23" },
  "metric_version": "m1",
  "metrics": [
    { "key": "effective_utilization", "value": 0.712, "unit": "ratio", "baseline": 0.681, "coverage": 0.96 },
    { "key": "waste_seat_minutes", "value": 41230, "unit": "seat_minutes", "baseline": 58900, "coverage": 0.96 },
    { "key": "find_seat_failure_rate", "value": 0.0099, "unit": "ratio", "baseline": 0.0129, "coverage": 0.88 },
    { "key": "floor_imbalance", "value": 4.0, "unit": "ratio", "baseline": 4.1, "coverage": 0.96 }
  ]
}
```

`GET /admin/reports/{report_key}?from=...&to=...&zone_id=...&group_by=day&format=json|csv`，`report_key` 取 `utilization`、`waste`、`violation`。`format=csv` 返回 `text/csv` 与 `Content-Disposition` 文件名，导出行数与生成时间写进响应头 `X-Row-Count`、`X-Generated-At`。

`GET /admin/bookings` 支持 `state`、`zone_id`、`from`、`to`、`page`、`size`，用于处置与核对。区域与座位维护按 REST 常规：

- `POST /admin/zones`、`PATCH /admin/zones/{zone_id}`：名称、容量、开放时段（Asia/Shanghai 同一日内且 `open_from < open_to`；相等或反序无效）、状态。
- `POST /admin/zones/{zone_id}/seats/import`：`multipart/form-data` 上传 CSV，返回 `{"imported": 120, "skipped": 3, "errors": [{"line": 41, "message": "重复座位号"}]}`。
- `GET /admin/zones/{zone_id}/seats`：管理员读取 `{items:[{id,label,status}]}`，状态为 `ACTIVE` / `DISABLED`，不依赖时段且无预约明细。
- `PATCH /admin/seats/{seat_id}`：新客户端发送 `{"status": "DISABLED", "reason": "..."}`（启用为 `ACTIVE`），不允许人工设置 `BOOKED`；停用不隐式释放已有预约，响应仍为 `Seat`。
- `POST /admin/zones/{zone_id}/closures`：`{"from": "...", "to": "...", "reason": "..."}` 临时闭馆，闭馆期请求预约返回 409 `RULE_VIOLATION`，`SEAT_NOT_AVAILABLE`。

所有管理端写操作要求 `reason`，写审计（7.5.5）。第二周前端演示 mock 不代表上述接口已实现或已联调。

### 3.8 政策模拟

`POST /admin/simulations` 基于当前生效政策与所选历史窗口执行确定性重放（模型版本 `booking-replay-v1`）。`candidate_params` 只提交要改的键，可用字段为 `grace_period_minutes`（5..60）、`away_timeout_minutes`（5..60）、`max_booking_minutes.single`（30..240）、`max_booking_minutes.daily`（60..720）；其余字段继承当前生效政策，至少一项须产生有效变化，否则返回 400 `VALIDATION_FAILED`。不支持字段、非整数或超范围返回 400 `VALIDATION_FAILED`，错误中会列出支持字段。

窗口 `from` / `to` 为 UTC 日期，`from < to`、`to <= UTC 今日`、跨度不超过 93 天；`to` 为右开边界。重放只读取独立只读账号下的 V27 视图（预约与状态事件已伪匿名化、区域容量），窗口与容量按 UTC 日边界切分，单次/单日上限按 Asia/Shanghai 自然日累计（跨日预约拆分分钟），把实际记录的 `STATE_IN_USE` / `STATE_AWAY` / `STATE_FINISHED` / `STATE_NO_SHOW` 重放到当前与候选政策下（取消预约不计入），不构造需求、到达或爽约数据。无历史时写入 `FAILED` 报告并在 `data_notes` 给出可操作原因，不会回退到旧预置报告。请求同步执行，返回 `202`、`simulation_id` 与 `poll_after_seconds`；结果只写 `simulation_report`，不生效，生效只能走 `POST /policies/{version}/activate`。

请求示例：

```json
{
  "baseline": "current",
  "candidate_params": {
    "grace_period_minutes": 20,
    "away_timeout_minutes": 20
  },
  "window": { "from": "2026-11-19", "to": "2026-12-17" }
}
```

`GET /admin/simulations/{simulation_id}` 返回任务与报告。DONE 报告的 `baseline` 为当前政策快照、`candidate` 为请求提交的候选覆盖项（未提交的键沿用基线），`results` 包含四项带 `baseline`、`candidate`、`delta`（候选−基线）与 `unit` 的指标：`effective_utilization`（有效利用率）、`waste_seat_minutes`（未使用座位分钟）、`missed_check_in_rate`（未按时签到率）、`rejected_booking_rate`（规则拒绝预约率）。`coverage` 为窗口内有预约记录的 UTC 天数占窗口天数比例；`direction_only` 仅为兼容保留且新任务恒为 false；历史已存 DONE 报告仍可读取。

```json
{
  "simulation_id": "sim_2c1",
  "status": "DONE",
  "baseline": { "policy_version": 2, "params": { "grace_period_minutes": 30, "away_timeout_minutes": 30, "max_booking_minutes": { "single": 240, "daily": 480 } } },
  "candidate": { "params": { "grace_period_minutes": 20, "away_timeout_minutes": 20 } },
  "window": { "from": "2026-11-19", "to": "2026-12-17" },
  "results": [
    { "key": "effective_utilization", "baseline": 0.412, "candidate": 0.405, "delta": -0.007, "unit": "ratio" },
    { "key": "waste_seat_minutes", "baseline": 2928000, "candidate": 2964000, "delta": 36000, "unit": "seat_minutes" },
    { "key": "missed_check_in_rate", "baseline": 0.0, "candidate": 0.04, "delta": 0.04, "unit": "ratio" },
    { "key": "rejected_booking_rate", "baseline": 0.0, "candidate": 0.0, "delta": 0.0, "unit": "ratio" }
  ],
  "direction_only": false,
  "coverage": 1.0,
  "data_notes": ["按所选日期重放已记录的预约与使用事件。"],
  "model_version": "booking-replay-v1",
  "created_at": "2026-12-18T00:00:00Z"
}
```

`GET /admin/attribution?policy_version=2&from=...&to=...` 读取已存模拟报告做 `before_after` 前后对比，字段有 `method: "before_after"` 与 `causal_claim: false`，并带 `source: "simulation_report"`；不做 DID 的平行趋势检验，也不是上线后实测。`from`/`to` 必须成对出现且 `from < to`，只传一个或顺序错误返回 400；都不传时取该政策版本最新 DONE 报告。

### 3.8.1 C1 配额与超发建议

`GET /admin/quota-advice?from=2026-11-23&to=2026-11-24` 返回仅建议的配额值，不修改政策或 `quota`：

- 输入为当前生效政策的 `oversell_ratio_max`、D3 的 `waste_estimate` expected waste 与 D1 的 P90；
- 只使用 waste coverage 与 D1 coverage 均达到 0.90、且 p90 非空的时段；每区域按 slot 的平均 `expected_waste_seat_minutes / duration_minutes` 得到浪费座位等价量，再以 `capacity * (1 - P90)` 作为 P90 下的余量和 `capacity * oversell_ratio_max` 作为政策上限，三者取最小值并向下取整；
- 响应固定 `advisory_only=true`、`applied=false`、`g4_passed=false`；G4 未通过，`feature_flag.oversell` 必须保持 false；
- prediction 开关关闭时不输出建议；D3 为 assumption-only 时该项 `assumption_only=true`，`confidence=MEDIUM`；
- C1/C3 都使用 D3 expected waste，不读取历史实际 waste。

```json
{
  "advisory_only": true,
  "applied": false,
  "g4_passed": false,
  "feature_flag_oversell": false,
  "policy_version": 2,
  "occupancy_model_version": "d1-2026w51",
  "waste_model_version": "d3-waste-2026w51-mock",
  "window": { "from": "2026-11-23", "to": "2026-11-24" },
  "items": [
    {
      "zone_id": "KTH Library",
      "duration_minutes": 30,
      "slot_count": 1,
      "expected_waste_seat_minutes": 600.0,
      "d1_p90": 0.5,
      "waste_coverage": 0.99,
      "d1_coverage": 0.99,
      "capacity": 100,
      "policy_oversell_ratio_max": 0.05,
      "suggested_extra_seats": 5,
      "suggested_oversell_ratio": 0.05,
      "assumption_only": true,
      "confidence": "MEDIUM"
    }
  ],
  "data_notes": [
    "C1 只给建议，不自动修改配额；G4 未通过，feature_flag.oversell 保持关闭。",
    "建议值使用 D3 expected waste 与 D1 P90 计算；当前 D3/D1 可使用 mock/assumption 工件。",
    "C1 不读取历史实际 waste。"
  ]
}
```

### 3.9 运维

`GET /admin/models` 列出模型版本与回测指标：

```json
{
  "items": [
    {
      "model_version": "b3-2026w51",
      "family": "DAILY_DEMAND",
      "trained_on": { "from": "2014-02-01", "to": "2022-05-31" },
      "status": "ACTIVE",
      "metrics": { "mae": 651, "persistence_mae": 835, "relative_gain": 0.220 },
      "gates": { "g1": "PASS" }
    },
    {
      "model_version": "b3-7d-2026w51",
      "family": "DAILY_DEMAND_7D",
      "trained_on": { "from": "2014-02-01", "to": "2018-08-31" },
      "status": "ACTIVE",
      "metrics": { "mae": 0.296707, "persistence_mae": 0.524968, "relative_gain": 0.400296, "relative_gain_weekly": 0.192068, "p50_coverage": 0.671477, "p90_coverage": 0.925445 },
      "gates": { "g1": "PASS" }
    },
    {
      "model_version": "d2-2026w51",
      "family": "FIND_SEAT",
      "trained_on": { "from": "2024-12-09", "to": "2025-07-31" },
      "status": "ACTIVE",
      "metrics": { "mae": 0.0295, "persistence_mae": 0.0299, "relative_gain": 0.013, "calibration_gap_pp": 3.1, "coverage": 0.94 },
      "gates": { "g2": "PASS", "g3": "PASS" }
    }
  ]
}
```

日粒度（旧 B3 与 B3-7D）看 `relative_gain ≥ 0.20`，30 分钟前瞻看相对 persistence 不劣 10% 与校准偏差，两条闸门不共用口径（R8）。B3-7D 的指标分母是过去 28 天均值，和旧 B3 的人次 MAE 不同，不能直接横向比较。

模型按 `family`（`DAILY_DEMAND` / `DAILY_DEMAND_7D` / `OCCUPANCY` / `FIND_SEAT` / `STAY_DURATION` / `NO_SHOW` / `WASTE`）各有一个生效指针。`metrics` 字段单位：`relative_gain`、`coverage` 为比例；`calibration_gap_pp` 为百分点（`3.1` = 3.1 pp，G2 上限 5 pp）；原日需求 MAE 为人次，B3-7D 的 MAE 为相对 28 天均值的比例误差，占用 MAE 为比例，找座 MAE 为概率误差。缺失指标显示未提供，不填零。发布资格由服务端 `gates` 决定，日粒度需 g1，另外两族需 g2、g3，缺失或任一 FAIL 均不可发布；`metrics.baseline=true` 标识 persistence 对比版本，可由服务端按基线验收策略切换，但只作对照，批处理与查询仍按 `ModelGatePolicy` 校验，gates 未通过时不生成数字/返回 `MODEL_UNAVAILABLE`。`metrics.assumption_only=true` 的 B1/B2/D3 mock 仅用于内部批量计算和演示，不生成用户可见的正式数字。模型列表同时返回服务端计算的 `release_eligible` 字段。

B3-7D 的 `p50_coverage` / `p90_coverage` 是离线诊断指标，不设 90% 分位覆盖硬门槛；当前 g1 只按相对 persistence 的误差改善判定。R8 的 90% 覆盖要求是 D1 短时占用与数据覆盖口径，不等于 B3-7D 的分位校准目标。

`POST /admin/models/{model_version}/activate` 带 `{"reason": "...", "confirm": true}` 和必填 UUID v7 `Idempotency-Key`，仅运维可切换目标模型所属族的生效指针，不影响其他族。理由拒绝纯空白，并去除首尾空白后入指纹；服务端校验发布闸门，未通过返回 400 `VALIDATION_FAILED`；带 `metrics.baseline=true` 的 persistence 对比版本可按基线验收策略切换，但仅用于对照，批处理与查询仍按 gates 降级。同一逻辑操作失败重试复用 key，返回首次 snapshot；同 key 异 actor 403，改目标、reason 或 confirm 为 400，无副作用。新切换或回滚使用新 key，回滚同样校验闸门，≤ 10 分钟（7.3.5）。`GET /admin/drift` 的滚动 MAE、区域份额位移与校历端口健康已实现按需只读检测（7.3.6）：滚动 MAE 连续 5 天超阈、最近 7 日区域预约份额相对前 7 日位移超阈、校历有效期届满后连续未更新满 7 天时返回触发码；有效期内即使 `as_of` 较早也不视为失联。当前份额仅到区域级代理指标，不含楼层或用户群体拆分；检测仅告警、不自动回滚。只读账号不可用、模型未通过发布闸门或观测不足时明确返回不可用/数据不足，不补数字。

`GET /admin/flags` 与 `PATCH /admin/flags` 管三元开关；开关落在 `feature_flag` 表，读取缓存 TTL 为 10 秒，响应带 `ETag: v<version>`，PATCH 可选带 `If-Match` 做乐观版本校验。`PATCH` 当前只接受 `feature_flag` 和 `reason`；G4 未通过时 `oversell` 不能开启，LLM 本轮不能开启，`prediction/waitlist` 可开关。

```json
{
  "policy_version": 12,
  "model_version": "d2-2026w51",
  "feature_flag": { "prediction": true, "waitlist": true, "oversell": false, "llm": false }
}
```

`PATCH` 只带要改的键，需要 `reason`，改完 1 分钟内生效（7.5.2）。`llm` 默认 `false`，本轮不实现 L1，开关留在契约里占位。G4 闸门没通过时 `oversell` 保持 `false`，配额按 1.0 走，这是 6.4 的硬约束在开关上的体现。

训练本身由 `ml` 侧命令行执行，不走 HTTP：训练、回测、导出 ONNX 都在离线侧完成后，再由 `activate` 把工件挂上。这样契约里只有一个生效入口。ONNX 输入输出头与版本切换边界见 [ONNX_CONTRACT.md](ONNX_CONTRACT.md)。

`GET /health` 公开，返回 `{"status": "UP", "degraded": [], "flags": {...}}`；`prediction` 或 `waitlist` 关闭时返回 `DEGRADED` 并列出 `PREDICTION_DISABLED`/`WAITLIST_DISABLED`。`degraded` 只表示当前降级项与原因，不把 LLM 或 G4 禁止的 `oversell` 当作故障。

## 4 数据结构与枚举

预约状态六种，与 5.6 一致：`PENDING_CHECKIN`、`IN_USE`、`AWAY`、`FINISHED`、`NO_SHOW`、`CANCELLED`。

结算原因六种，与 5.7 一致：`CHECK_OUT`、`SESSION_END`、`AWAY_TIMEOUT`、`NO_SHOW`、`FORCED_RELEASE`、`USER_CANCEL`。原因是受控枚举，账本与幂等键都以它为键，新增要同时改 5.7 与本文。

其余枚举：

| 字段 | 取值 |
|---|---|
| `seat.status` | `AVAILABLE`、`BOOKED`、`CLOSED` |
| `band` | `LOW`、`MEDIUM`、`HIGH` |
| `insufficient_reason` | `PREDICTION_DISABLED`、`COVERAGE_INSUFFICIENT`、`MODEL_UNAVAILABLE`、`NOT_READY` |
| `waitlist.status` | `WAITING`、`OFFERED`、`CONFIRMED`、`EXPIRED`、`CANCELLED` |
| `appeal.status` | `OPEN`、`REVERSED`、`REJECTED` |
| `appeal.reason_type` | `SYSTEM_ERROR`、`EXEMPTION`、`OTHER` |
| `confidence` | `HIGH`、`MEDIUM`、`LOW` |
| `policy.status` | `DRAFT`、`ACTIVE`、`RETIRED` |
| `model.status` | `CANDIDATE`、`ACTIVE`、`ROLLED_BACK` |
| `simulation.status` | `QUEUED`、`RUNNING`、`DONE`、`FAILED` |

## 5 两条硬约束

第一，任何端点都不能写信用分。信用分由账本派生，申诉撤销走追加冲正条目（7.2.6）。

第二，预测端点只读业务视图、只写三张结果表。契约上体现为预测相关接口没有写方法，内部打分落库也不对客户端暴露（7.2.5、3.6）。

## 6 不在本契约内

- `L1` 自然语言转检索参数与 `A1` 异常检测：本轮不实现，接口不预留（SRS 4.1 的 P2）。
- 对接真实校方系统、多校区、支付、原生 App 的接口，按 4.1 的非目标不做。
- 统一身份认证的对接细节：本轮用本地账号，`IdentityProviderPort` 只留实现位（DESIGN 7.4）。
- 短信与邮件通知：站内消息走 `/notifications`，外部渠道不排期。
