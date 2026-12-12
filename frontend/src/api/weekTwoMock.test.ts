import { afterEach, beforeEach, expect, test, vi } from 'vitest'
import { apiGet, apiGetReportCsv, apiImportSeats, apiPatch, apiPost } from './client'
import { newIdempotencyKey } from './idempotency'
import { minutesInShanghaiDay, mockFetch } from './weekTwoMock'

beforeEach(() => {
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'true')
})
afterEach(() => { vi.unstubAllEnvs(); vi.useRealTimers() })

async function login(username: string) {
  return (await apiPost('/auth/login', { username, password: 'demo' }, {})).access_token
}

test('公开规则与完整生产目录同版本解析默认值、部分覆盖与零正值，学生不返回全量参数', async () => {
  const admin = { token: await login('admin') }
  const student = { token: await login('student') }
  const initial = await apiGet('/policies/current', admin)
  const defaults = { R_NO_SHOW: -5, R_AWAY_TIMEOUT: -2, R_CHECK_OUT: 1, R_SESSION_END: 0, R_USER_CANCEL: 0 }
  const catalog = (await apiGet('/credit/rules', admin)).items
  expect(catalog).toEqual([
    { code: 'R_NO_SHOW', description: '超过宽限期未签到', delta: -5, window_days: 180, appealable: true },
    { code: 'R_AWAY_TIMEOUT', description: '暂离超时未返回', delta: -2, window_days: 180, appealable: true },
    { code: 'R_CHECK_OUT', description: '主动离座释放', delta: 1, window_days: 180, appealable: false },
    { code: 'R_SESSION_END', description: '时段结束正常结算', delta: 0, window_days: 180, appealable: false },
    { code: 'R_USER_CANCEL', description: '取消预约', delta: 0, window_days: 180, appealable: false },
  ])
  expect(initial.params?.credit_rule_deltas).toEqual({})
  expect(initial.public_params.credit_rule_deltas).toEqual(defaults)
  expect(await apiGet('/policies/current', student)).not.toHaveProperty('params')
  const changes = { R_NO_SHOW: 0, R_AWAY_TIMEOUT: 3 }
  const draft = await apiPost('/policies', { params: { credit_rule_deltas: changes }, reason: '部分覆盖零正分值' }, admin)
  const detail = await apiGet('/policies/{version}', { ...admin, pathParams: { version: String(draft.policy_version) } })
  expect(detail.params?.credit_rule_deltas).toEqual(changes)
  expect(detail.public_params.credit_rule_deltas).toEqual({ ...defaults, ...changes })
  expect((await apiGet('/credit/rules', student)).items).toEqual(catalog)
  const activate = (version: number) => apiPost('/policies/{version}/activate', { confirm: true, reason: '验证同版本生效规则' },
    { ...admin, pathParams: { version: String(version) }, idempotencyKey: newIdempotencyKey() })
  try {
    await activate(draft.policy_version)
    const current = await apiGet('/policies/current', student)
    expect(current.policy_version).toBe(draft.policy_version)
    expect(current).not.toHaveProperty('params')
    expect(current.public_params.credit_rule_deltas).toEqual({ ...defaults, ...changes })
    expect(Object.fromEntries((await apiGet('/credit/rules', student)).items.map((rule) => [rule.code, rule.delta])))
      .toEqual(current.public_params.credit_rule_deltas)
    expect((await apiGet('/policies/{version}', { ...admin, pathParams: { version: String(initial.policy_version) } })).public_params.credit_rule_deltas).toEqual(defaults)
    for (const code of ['DEMO_AWAY_TIMEOUT', 'DEMO_CHECK_OUT', 'DEMO_SESSION_END', 'DEMO_CANCEL']) {
      await expect(apiPost('/policies', { params: { credit_rule_deltas: { [code]: -1 } }, reason: '演示别名不是生产规则' }, admin))
        .rejects.toMatchObject({ status: 400 })
    }
  } finally {
    await activate(initial.policy_version)
  }
})

test('停用与时段关闭状态分开，管理权限独立执行且不能人工设置 BOOKED', async () => {
  const token = await login('admin')
  const student = await login('student2')
  const zone = { pathParams: { zone_id: 'zn_east' } }
  const seat = { pathParams: { seat_id: 'seat_e1' } }
  const closedWindow = { slot_start: '2030-03-18T07:00:00+08:00', duration_minutes: '30' }
  const openWindow = { ...closedWindow, slot_start: '2030-03-18T10:00:00+08:00' }
  await expect(apiGet('/admin/zones/{zone_id}/seats', { ...zone, token: student })).rejects.toMatchObject({ status: 403 })
  await expect(apiPatch('/admin/seats/{seat_id}', { status: 'DISABLED', reason: '维修' }, { ...seat, token: student })).rejects.toMatchObject({ status: 403 })
  await expect(apiPatch('/admin/seats/{seat_id}', { status: 'BOOKED', reason: '错误操作' }, { ...seat, token })).rejects.toMatchObject({ status: 400 })
  const outsideHours = await apiGet('/zones/{zone_id}/seats', { ...zone, token: student, query: closedWindow })
  expect(outsideHours.seats.every(({ status }) => status === 'CLOSED')).toBe(true)
  const managed = await apiGet('/admin/zones/{zone_id}/seats', { ...zone, token })
  expect(managed.items[0]).toMatchObject({ id: 'seat_e1', status: 'ACTIVE' })
  expect(managed.items[2]).toMatchObject({ id: 'seat_e3', status: 'DISABLED' })

  const booking = await apiPost('/bookings', { seat_id: 'seat_e1', slot_start: openWindow.slot_start, duration_minutes: 30 }, {
    token: student, idempotencyKey: newIdempotencyKey(),
  })
  await apiPatch('/admin/seats/{seat_id}', { status: 'DISABLED', reason: '维修' }, { ...seat, token })
  expect(await apiGet('/bookings/{booking_id}', { token: student, pathParams: { booking_id: booking.id } })).toMatchObject({ state: 'PENDING_CHECKIN' })
  const publicMap = await apiGet('/zones/{zone_id}/seats', { ...zone, token: student, query: openWindow })
  expect(publicMap.seats[0]).toMatchObject({ id: 'seat_e1', status: 'CLOSED' })
  expect(publicMap.seats[0]).not.toHaveProperty('booking_id')
  const anotherStudent = await login('student')
  expect((await apiGet('/bookings', { token: anotherStudent })).items).not.toContainEqual(expect.objectContaining({ id: booking.id }))
  await expect(apiGet('/bookings/{booking_id}', { token: anotherStudent, pathParams: { booking_id: booking.id } })).rejects.toMatchObject({ status: 403 })
  await apiPatch('/admin/seats/{seat_id}', { status: 'ACTIVE', reason: '维修完成' }, { ...seat, token })
})

test('小于 5 人的演示分组不出现在看板、三种 JSON 与 CSV', async () => {
  const token = await login('admin')
  const query = { zone_id: 'zn_north' }
  expect((await apiGet('/admin/overview', { query, token })).metrics).toEqual([])
  const { metrics } = await apiGet('/admin/overview', { query: { zone_id: 'zn_east' }, token })
  expect(metrics.map(({ key }) => key).sort()).toEqual(['effective_utilization', 'find_seat_failure_rate', 'floor_imbalance', 'waste_seat_minutes'])
  expect(metrics.find(({ key }) => key === 'floor_imbalance')).toMatchObject({ unit: 'ratio', coverage: 0.96 })
  for (const report of ['utilization', 'waste', 'violation'] as const) {
    expect((await apiGet('/admin/reports/{report_key}', { query, token, pathParams: { report_key: report } })).rows).toEqual([])
    const csv = await apiGetReportCsv(report, { query, token })
    expect((await csv.text()).trim().split('\r\n')).toHaveLength(1)
  }
})

test('按上海时间校验新预约，并按该笔预约的签到窗口与座位码拒绝越界', async () => {
  vi.setSystemTime(new Date('2031-03-18T09:45:00+08:00'))
  const token = await login('student')
  const create = (slot_start: string, seat_id = 'seat_e1', duration_minutes = 30) => apiPost('/bookings', { seat_id, slot_start, duration_minutes }, {
    token, idempotencyKey: newIdempotencyKey(),
  })
  await expect(create('2031-03-18T09:30:00+08:00')).rejects.toMatchObject({ status: 409, code: 'RULE_VIOLATION', detail: expect.stringContaining('已过'),
    problem: { violations: [expect.objectContaining({ code: 'SLOT_EXPIRED' })] } })
  await expect(create('2031-03-18T10:00:00+08:15')).rejects.toMatchObject({ status: 400, detail: expect.stringContaining('半点') })
  await expect(create('2031-02-30T10:00:00+08:00')).rejects.toMatchObject({ status: 400 })
  await expect(create('2031-03-18T10:00:00+08:00', 'seat_e1', 45)).rejects.toMatchObject({ status: 400, code: 'VALIDATION_FAILED' })
  await expect(create('2031-03-18T22:00:00+08:00')).rejects.toMatchObject({ status: 409, code: 'RULE_VIOLATION',
    problem: { violations: [expect.objectContaining({ code: 'ZONE_CLOSED' })] } })
  const first = await create('2031-03-18T02:00:00Z')
  const second = await create('2031-03-18T10:30:00+08:00', 'seat_e2')
  expect(first.slot.start).toBe('2031-03-18T10:00:00.000+08:00')
  const check = (booking_id: string, seat_code: string) => apiPost('/bookings/{booking_id}/check-in', { seat_code }, {
    token, pathParams: { booking_id }, idempotencyKey: newIdempotencyKey(),
  })
  await expect(check(first.id, 'demo-E-01')).rejects.toMatchObject({ status: 409, code: 'BOOKING_STATE_CONFLICT', detail: expect.stringContaining('尚未') })
  vi.setSystemTime(new Date('2031-03-18T10:00:00+08:00'))
  await expect(check(first.id, 'demo-E-02')).rejects.toMatchObject({ status: 409, code: 'SEAT_CODE_INVALID' })
  await expect(check(first.id, 'demo-E-01')).resolves.toMatchObject({ state: 'IN_USE' })
  vi.setSystemTime(new Date(Date.parse(second.check_in_deadline!) + 1))
  await expect(check(second.id, 'demo-E-02')).rejects.toMatchObject({ status: 409, code: 'BOOKING_STATE_CONFLICT', detail: expect.stringContaining('超过') })
})

test('严格起点边界允许等于 now，RFC3339 不同偏移的同一时刻一致拒绝过期', async () => {
  const now = Date.parse('2034-03-18T10:00:00+08:00')
  vi.setSystemTime(now)
  const token = await login('student')
  const create = (slot_start: string, seat_id: string) => apiPost('/bookings', { seat_id, slot_start, duration_minutes: 30 }, { token, idempotencyKey: newIdempotencyKey() })
  await expect(create('2034-03-18T10:00:00+08:00', 'seat_e1')).resolves.toMatchObject({ slot: { start: '2034-03-18T10:00:00.000+08:00' } })
  await expect(create('2034-03-18T02:00:00Z', 'seat_e2')).resolves.toMatchObject({ slot: { start: '2034-03-18T10:00:00.000+08:00' } })
  vi.setSystemTime(now + 1)
  for (const start of ['2034-03-18T10:00:00+08:00', '2034-03-18T02:00:00Z', '2034-03-17T21:00:00-05:00']) {
    await expect(create(start, 'seat_e1')).rejects.toMatchObject({ status: 409, code: 'RULE_VIOLATION', problem: { violations: [expect.objectContaining({ code: 'SLOT_EXPIRED' })] } })
  }
})

test('预约成功后即使起点已过，幂等重放仍返回首次状态与响应体', async () => {
  vi.setSystemTime(new Date('2034-03-20T09:50:00+08:00'))
  const token = await login('student')
  const init = { method: 'POST', headers: { Authorization: `Bearer ${token}`, 'Idempotency-Key': newIdempotencyKey() },
    body: JSON.stringify({ seat_id: 'seat_e1', slot_start: '2034-03-20T10:00:00+08:00', duration_minutes: 30 }) }
  const first = await mockFetch('/api/v1/bookings', init)
  expect(first.status).toBe(201)
  const body = await first.json()
  vi.setSystemTime(new Date('2034-03-20T10:01:00+08:00'))
  const replay = await mockFetch('/api/v1/bookings', init)
  expect(replay.status).toBe(first.status)
  expect(replay.headers.get('Idempotent-Replay')).toBe('true')
  expect(await replay.json()).toEqual(body)
})

test('暂离返回跨轮使用新键，同键始终重放原 snapshot 而不再次变更当前状态', async () => {
  vi.setSystemTime(new Date('2034-03-22T10:00:00+08:00'))
  const token = await login('student')
  const booking = await apiPost('/bookings', { seat_id: 'seat_e1', slot_start: '2034-03-22T10:00:00+08:00', duration_minutes: 60 }, { token, idempotencyKey: newIdempotencyKey() })
  const options = { token, pathParams: { booking_id: booking.id } }
  await apiPost('/bookings/{booking_id}/check-in', { seat_code: 'demo-E-01' }, { ...options, idempotencyKey: newIdempotencyKey() })
  const awayKey = newIdempotencyKey()
  const returnKey = newIdempotencyKey()
  const call = (action: 'away' | 'return', key = newIdempotencyKey()) => mockFetch(`/api/v1/bookings/${booking.id}/${action}`, {
    method: 'POST', headers: { Authorization: `Bearer ${token}`, 'Idempotency-Key': key },
  })
  const firstAway = await call('away', awayKey)
  expect(firstAway.status).toBe(200)
  expect(firstAway.headers.has('Idempotent-Replay')).toBe(false)
  const away = await firstAway.json()
  expect(away.state).toBe('AWAY')
  const firstReturn = await call('return', returnKey)
  expect(firstReturn.status).toBe(200)
  expect(firstReturn.headers.has('Idempotent-Replay')).toBe(false)
  const returned = await firstReturn.json()
  expect(returned.state).toBe('IN_USE')
  const secondAway = await call('away')
  expect(secondAway.status).toBe(200)
  expect(secondAway.headers.has('Idempotent-Replay')).toBe(false)
  expect((await secondAway.json()).state).toBe('AWAY')
  const oldReturn = await call('return', returnKey)
  expect(oldReturn.headers.get('Idempotent-Replay')).toBe('true')
  expect(await oldReturn.json()).toEqual(returned)
  expect((await apiGet('/bookings/{booking_id}', options)).state).toBe('AWAY')
  const secondReturn = await call('return')
  expect(secondReturn.status).toBe(200)
  expect(secondReturn.headers.has('Idempotent-Replay')).toBe(false)
  expect((await secondReturn.json()).state).toBe('IN_USE')
  const oldAway = await call('away', awayKey)
  expect(oldAway.headers.get('Idempotent-Replay')).toBe('true')
  expect(await oldAway.json()).toEqual(away)
  expect((await apiGet('/bookings/{booking_id}', options)).state).toBe('IN_USE')
})

test('同键创建按原请求语义匹配：JSON 顺序与等价 offset 可重放，改参数或 actor 无新副作用', async () => {
  vi.setSystemTime(new Date('2034-03-23T09:50:00+08:00'))
  const token = await login('student')
  const other = await login('student2')
  const key = newIdempotencyKey()
  const body = { seat_id: 'seat_e1', slot_start: '2034-03-23T10:00:00+08:00', duration_minutes: 30 }
  const call = (payload: object, bearer = token) => mockFetch('/api/v1/bookings', { method: 'POST', headers: { Authorization: `Bearer ${bearer}`, 'Idempotency-Key': key }, body: JSON.stringify(payload) })
  const first = await call(body)
  expect(first.status).toBe(201)
  const original = await first.json()
  vi.setSystemTime(new Date('2034-03-23T10:01:00+08:00'))
  const replay = await call({ duration_minutes: 30, slot_start: '2034-03-23T02:00:00Z', seat_id: 'seat_e1' })
  expect(replay.status).toBe(201)
  expect(replay.headers.get('Idempotent-Replay')).toBe('true')
  expect(await replay.json()).toEqual(original)
  for (const change of [{ seat_id: 'seat_e2' }, { duration_minutes: 60 }, { slot_start: '2034-03-23T10:30:00+08:00' }]) {
    const rejected = await call({ ...body, ...change })
    expect(rejected.status).toBe(400)
    expect(rejected.headers.has('Idempotent-Replay')).toBe(false)
    expect(await rejected.json()).toMatchObject({ code: 'VALIDATION_FAILED' })
  }
  const foreign = await call({ ...body, slot_start: '2034-03-23T10:30:00+08:00' }, other)
  expect(foreign.status).toBe(403)
  expect(foreign.headers.has('Idempotent-Replay')).toBe(false)
  expect(await foreign.json()).toMatchObject({ code: 'FORBIDDEN' })
  expect((await apiGet('/bookings', { token })).items.filter((item) => item.id === original.id)).toEqual([original])
  expect((await apiGet('/bookings', { token: other })).items.some((item) => item.slot.start.startsWith('2034-03-23'))).toBe(false)
})

test('无 body 的同键请求仍保护 actor、op 和资源，不迁移其他预约或当前状态', async () => {
  vi.setSystemTime(new Date('2034-03-24T10:00:00+08:00'))
  const token = await login('student')
  const other = await login('student2')
  const create = async (seat_id: string, bearer: string, seat_code: string) => {
    const booking = await apiPost('/bookings', { seat_id, slot_start: '2034-03-24T10:00:00+08:00', duration_minutes: 30 }, { token: bearer, idempotencyKey: newIdempotencyKey() })
    return apiPost('/bookings/{booking_id}/check-in', { seat_code }, { token: bearer, pathParams: { booking_id: booking.id }, idempotencyKey: newIdempotencyKey() })
  }
  const first = await create('seat_e1', token, 'demo-E-01')
  const second = await create('seat_e2', token, 'demo-E-02')
  const third = await create('seat_n1', other, 'demo-N-01')
  const key = newIdempotencyKey()
  const call = (booking_id: string, action: 'away' | 'return', bearer = token) => mockFetch(`/api/v1/bookings/${booking_id}/${action}`, {
    method: 'POST', headers: { Authorization: `Bearer ${bearer}`, 'Idempotency-Key': key },
  })
  expect((await call(first.id, 'away')).status).toBe(200)
  for (const [booking_id, action, bearer, status] of [[second.id, 'away', token, 400], [first.id, 'return', token, 400], [third.id, 'away', other, 403]] as const) {
    const response = await call(booking_id, action, bearer)
    expect(response.status).toBe(status)
    expect(response.headers.has('Idempotent-Replay')).toBe(false)
    expect(await response.json()).toMatchObject({ code: status === 403 ? 'FORBIDDEN' : 'VALIDATION_FAILED' })
  }
  for (const [booking_id, bearer, state] of [[first.id, token, 'AWAY'], [second.id, token, 'IN_USE'], [third.id, other, 'IN_USE']]) {
    expect((await apiGet('/bookings/{booking_id}', { token: bearer, pathParams: { booking_id } })).state).toBe(state)
  }
})

test('签到码与生效理由的原始内容参与指纹，不新增 trim 或依赖 JSON 属性顺序', async () => {
  vi.setSystemTime(new Date('2034-03-25T10:00:00+08:00'))
  const token = await login('student')
  const admin = await login('admin')
  const booking = await apiPost('/bookings', { seat_id: 'seat_e1', slot_start: '2034-03-25T10:00:00+08:00', duration_minutes: 30 }, { token, idempotencyKey: newIdempotencyKey() })
  const checkOptions = { token, pathParams: { booking_id: booking.id }, idempotencyKey: newIdempotencyKey() }
  await apiPost('/bookings/{booking_id}/check-in', { seat_code: 'demo-E-01' }, checkOptions)
  await expect(apiPost('/bookings/{booking_id}/check-in', { seat_code: 'demo-E-01 ' }, checkOptions)).rejects.toMatchObject({ status: 400, code: 'VALIDATION_FAILED' })
  const version = (await apiGet('/policies/current', { token: admin })).policy_version
  const options = { token: admin, pathParams: { version: String(version) }, idempotencyKey: newIdempotencyKey() }
  const original = await apiPost('/policies/{version}/activate', { confirm: true, reason: '核对原请求' }, options)
  await expect(apiPost('/policies/{version}/activate', { reason: '核对原请求', confirm: true }, options)).resolves.toEqual(original)
  await expect(apiPost('/policies/{version}/activate', { confirm: true, reason: '核对原请求 ' }, options)).rejects.toMatchObject({ status: 400, code: 'VALIDATION_FAILED' })
  expect((await apiGet('/policies/current', { token: admin })).policy_version).toBe(version)
})

test('同日营业允许 end 等于 close，闭馆与跨夜新预约使用 ZONE_CLOSED', async () => {
  vi.setSystemTime(new Date('2034-03-21T07:00:00+08:00'))
  const token = await login('student')
  const admin = await login('admin')
  for (const [open_from, open_to] of [['22:00', '02:00'], ['08:00', '08:00']]) {
    await expect(apiPost('/admin/zones', { name: '非法营业区间', capacity: 2, open_from, open_to, reason: '边界验证' }, { token: admin }))
      .rejects.toMatchObject({ status: 400 })
  }
  const create = (slot_start: string, duration_minutes: number) => apiPost('/bookings', { seat_id: 'seat_e1', slot_start, duration_minutes }, { token, idempotencyKey: newIdempotencyKey() })
  await expect(create('2034-03-21T13:30:00Z', 30)).resolves.toMatchObject({ slot: { end: '2034-03-21T22:00:00.000+08:00' } })
  for (const [slot_start, minutes] of [['2034-03-21T07:30:00+08:00', 30], ['2034-03-21T21:30:00+08:00', 60], ['2034-03-21T22:00:00+08:00', 30], ['2034-03-21T23:30:00+08:00', 60]] as const) {
    await expect(create(slot_start, minutes)).rejects.toMatchObject({ status: 409, code: 'RULE_VIOLATION', problem: { violations: [expect.objectContaining({ code: 'ZONE_CLOSED' })] } })
    expect((await apiGet('/zones/{zone_id}/seats', { token, pathParams: { zone_id: 'zn_east' }, query: { slot_start, duration_minutes: String(minutes) } })).seats.every((seat) => seat.status === 'CLOSED')).toBe(true)
  }
})

test.each([
  ['2034-03-17', 30, '2034-03-17T23:30:00+08:00', '2034-03-18T00:30:00+08:00'],
  ['2034-03-18', 30, '2034-03-17T23:30:00+08:00', '2034-03-18T00:30:00+08:00'],
  ['2034-03-18', 30, '2034-03-17T15:30:00Z', '2034-03-17T16:30:00Z'],
  ['2034-03-18', 0, '2034-03-17T23:30:00+08:00', '2034-03-18T00:00:00+08:00'],
  ['2034-03-18', 1440, '2034-03-17T23:00:00+08:00', '2034-03-19T01:00:00+08:00'],
  ['2034-03-19', 0, '2034-03-17T23:30:00+08:00', '2034-03-18T00:30:00+08:00'],
] as const)('历史跨界区间在上海 %s 只累计 %i 分钟', (date, minutes, start, end) => {
  expect(minutesInShanghaiDay({ start, end }, date)).toBe(minutes)
})

test('新政策只改变新预约的签到宽限，签到不得越过原截止或到达时段结束', async () => {
  vi.setSystemTime(new Date('2031-03-19T09:45:00+08:00'))
  const token = await login('student')
  const admin = await login('admin')
  const create = (seat_id: string, slot_start: string) => apiPost('/bookings', { seat_id, slot_start, duration_minutes: 30 }, {
    token, idempotencyKey: newIdempotencyKey(),
  })
  const check = (booking_id: string, seat_code: string) => apiPost('/bookings/{booking_id}/check-in', { seat_code }, {
    token, pathParams: { booking_id }, idempotencyKey: newIdempotencyKey(),
  })
  const activate = (version: number) => apiPost('/policies/{version}/activate', { confirm: true, reason: '验证预约所用政策' }, {
    token: admin, pathParams: { version: String(version) }, idempotencyKey: newIdempotencyKey(),
  })
  const prior = await create('seat_e1', '2031-03-19T10:00:00+08:00')
  const draft = await apiPost('/policies', { params: { grace_period_minutes: 30 }, reason: '调整签到宽限' }, { token: admin })
  await activate(draft.policy_version)
  try {
    const current = await create('seat_e2', prior.slot.start)
    const end = await create('seat_e2', '2031-03-19T10:30:00+08:00')
    expect(prior).toMatchObject({ policy_version: 12, grace_period_minutes: 15, check_in_deadline: '2031-03-19T02:15:00.000Z' })
    expect(current).toMatchObject({ policy_version: draft.policy_version, grace_period_minutes: 30, check_in_deadline: '2031-03-19T02:30:00.000Z' })
    vi.setSystemTime(new Date('2031-03-19T10:15:00+08:00'))
    await expect(check(prior.id, 'demo-E-01')).rejects.toMatchObject({ status: 409, code: 'BOOKING_STATE_CONFLICT' })
    await expect(check(current.id, 'demo-E-02')).resolves.toMatchObject({ state: 'IN_USE' })
    vi.setSystemTime(new Date(end.slot.end))
    await expect(check(end.id, 'demo-E-02')).rejects.toMatchObject({ status: 409, code: 'BOOKING_STATE_CONFLICT' })
  } finally {
    await activate(prior.policy_version)
  }
})

test('演示会话有效期为八小时，过期边界阻止 bearer 访问', async () => {
  const time = Date.parse('2030-03-18T09:45:00+08:00')
  vi.setSystemTime(time)
  const session = await apiPost('/auth/login', { username: 'student', password: 'demo' }, {})
  expect(Date.parse(session.expires_at) - time).toBe(8 * 3_600_000)
  vi.setSystemTime(time + 8 * 3_600_000 - 1)
  await expect(apiGet('/auth/me', { token: session.access_token })).resolves.toMatchObject({ role: 'STUDENT' })
  vi.setSystemTime(time + 8 * 3_600_000)
  await expect(apiGet('/auth/me', { token: session.access_token })).rejects.toMatchObject({ status: 401, code: 'UNAUTHENTICATED' })
})

test('区域 PATCH 保存容量和演示状态，关停阻止新预约但保留座位、旧预约及账本', async () => {
  vi.setSystemTime(new Date('2033-03-18T09:45:00+08:00'))
  const token = await login('student')
  const admin = await login('admin')
  const zone = await apiPost('/admin/zones', { name: '区域维护测试区', capacity: 4, open_from: '08:00', open_to: '18:00', reason: '新增' }, { token: admin })
  const pathParams = { zone_id: zone.id }
  const update = (changes: { capacity?: number; status?: string }) => apiPatch('/admin/zones/{zone_id}', { reason: '区域调整', ...changes },
    { token: admin, pathParams, idempotencyKey: newIdempotencyKey() })
  const upload = (labels: string) => apiImportSeats(zone.id, new File([`label\n${labels}`], 'seats.csv', { type: 'text/csv' }), { token: admin })
  const managed = () => apiGet('/admin/zones/{zone_id}/seats', { token: admin, pathParams })
  const map = (slot_start: string) => apiGet('/zones/{zone_id}/seats', { token, pathParams, query: { slot_start, duration_minutes: '30' } })
  const start = '2033-03-18T10:00:00+08:00'
  const reserve = (seat_id: string) => apiPost('/bookings', { seat_id, slot_start: start, duration_minutes: 30 },
    { token, idempotencyKey: newIdempotencyKey() })
  await expect(upload('M-01\nM-02')).resolves.toMatchObject({ imported: 2, skipped: 0 })
  const before = await managed()
  const booking = await reserve(before.items[0].id)
  const ledger = await apiGet('/credit/ledger', { token })

  await expect(update({ capacity: 0 })).rejects.toMatchObject({ status: 400, code: 'VALIDATION_FAILED' })
  await expect(update({ status: 'DISABLED' })).rejects.toMatchObject({ status: 400, code: 'VALIDATION_FAILED' })
  await expect(update({ capacity: 1, status: 'DEMO_CLOSED' })).resolves.toMatchObject({ seat_total: 2, seat_available: 0 })
  const read = (await apiGet('/zones', { token })).items.find(({ id }) => id === zone.id)
  expect(read).toMatchObject({ seat_total: 2, seat_available: 0 })
  expect(read).not.toHaveProperty('capacity')
  expect(read).not.toHaveProperty('status')
  expect((await map(start)).seats.map(({ status }) => status)).toEqual(['CLOSED', 'CLOSED'])
  await expect(reserve(before.items[1].id)).rejects.toMatchObject({ status: 409, code: 'RULE_VIOLATION',
    problem: { violations: [expect.objectContaining({ code: 'ZONE_CLOSED' })] } })
  await expect(managed()).resolves.toEqual(before)
  await expect(apiGet('/bookings/{booking_id}', { token, pathParams: { booking_id: booking.id } })).resolves.toEqual(booking)
  await expect(apiGet('/credit/ledger', { token })).resolves.toEqual(ledger)
  await expect(upload('M-03')).resolves.toMatchObject({ imported: 0, skipped: 1, errors: [{ line: 2, message: '已达到区域容量。' }] })

  const from = '2033-03-18T10:30:00+08:00'
  await apiPost('/admin/zones/{zone_id}/closures', { from, to: '2033-03-18T11:00:00+08:00', reason: '检修' }, { token: admin, pathParams })
  await update({ capacity: 3 })
  expect((await map(start)).seats.map(({ status }) => status)).toEqual(['CLOSED', 'CLOSED'])
  await expect(upload('M-03\nM-04')).resolves.toMatchObject({ imported: 1, skipped: 1 })
  await update({ status: 'DEMO_OPEN' })
  expect((await map(start)).seats.map(({ status }) => status)).toEqual(['BOOKED', 'AVAILABLE', 'AVAILABLE'])
  expect((await map(from)).seats.every(({ status }) => status === 'CLOSED')).toBe(true)
  expect((await map('2033-03-18T18:00:00+08:00')).seats.every(({ status }) => status === 'CLOSED')).toBe(true)
  await expect(reserve(before.items[1].id)).resolves.toMatchObject({ state: 'PENDING_CHECKIN' })
})

test('临时闭馆关闭重叠地图并阻止新预约，不释放已有预约，也不给闭馆备选', async () => {
  vi.setSystemTime(new Date('2032-03-18T09:45:00+08:00'))
  const token = await login('student')
  const admin = await login('admin')
  const pathParams = { zone_id: 'zn_east' }
  const options = { token, pathParams }
  const bookAt = (seat_id: string, slot_start: string, duration_minutes = 30) => apiPost('/bookings', { seat_id, slot_start, duration_minutes }, {
    token, idempotencyKey: newIdempotencyKey(),
  })
  const prior = await bookAt('seat_e2', '2032-03-18T11:00:00+08:00')
  const from = '2032-03-18T10:45:00+08:00'
  const to = '2032-03-18T12:00:00+08:00'
  await expect(apiPost('/admin/zones/{zone_id}/closures', { from, to, reason: '施工' }, options)).rejects.toMatchObject({ status: 403 })
  const close = (payload: { from: string; to: string; reason: string }) => apiPost('/admin/zones/{zone_id}/closures', payload, { token: admin, pathParams })
  await expect(close({ from: '2032-02-30T10:45:00+08:00', to, reason: '施工' })).rejects.toMatchObject({ status: 400, code: 'VALIDATION_FAILED' })
  await expect(close({ from: to, to: from, reason: '施工' })).rejects.toMatchObject({ status: 400, code: 'VALIDATION_FAILED' })
  await expect(close({ from, to, reason: '  ' })).rejects.toMatchObject({ status: 400, code: 'VALIDATION_FAILED' })
  await expect(close({ from, to, reason: '施工' })).resolves.toMatchObject({ from, to })
  const map = await apiGet('/zones/{zone_id}/seats', {
    ...options, query: { slot_start: '2032-03-18T10:30:00+08:00', duration_minutes: '30' },
  })
  expect(map.seats.every(({ status }) => status === 'CLOSED')).toBe(true)
  await expect(bookAt('seat_e2', '2032-03-18T11:00:00+08:00')).rejects.toMatchObject({ status: 409, code: 'RULE_VIOLATION',
    problem: { violations: [expect.objectContaining({ code: 'ZONE_CLOSED' })] } })
  await expect(apiGet('/bookings/{booking_id}', { token, pathParams: { booking_id: prior.id } })).resolves.toMatchObject({ state: 'PENDING_CHECKIN' })
  await bookAt('seat_e2', '2032-03-18T10:00:00+08:00')
  const conflict = await bookAt('seat_e2', '2032-03-18T10:00:00+08:00').catch((error) => error)
  expect(conflict).toMatchObject({ status: 409, code: 'SEAT_TAKEN' })
  const alternatives = conflict.problem.alternatives as { id: string; label: string; zone: { id: string }; status: string }[]
  expect(alternatives.length).toBeGreaterThan(0)
  expect(alternatives.length).toBeLessThanOrEqual(3)
  for (const item of alternatives) {
    expect(item).toMatchObject({ status: 'AVAILABLE' })
    const current = await apiGet('/zones/{zone_id}/seats', { token, pathParams: { zone_id: item.zone.id },
      query: { slot_start: '2032-03-18T10:00:00+08:00', duration_minutes: '30' } })
    expect(current.seats.some((seat) => seat.id === item.id && seat.status === 'AVAILABLE')).toBe(true)
  }
  await apiPost('/admin/zones/{zone_id}/closures', {
    from: '2032-03-18T19:30:00+08:00', to: '2032-03-18T22:00:00+08:00', reason: '晚间检修',
  }, { token: admin, pathParams })
  await bookAt('seat_n1', '2032-03-18T19:30:00+08:00')
  await expect(bookAt('seat_n1', '2032-03-18T19:30:00+08:00')).rejects.toMatchObject({
    code: 'SEAT_TAKEN', detail: expect.stringContaining('暂无可用备选'), problem: { alternatives: [] },
  })
})
