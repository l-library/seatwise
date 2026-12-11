import { afterEach, beforeEach, expect, test, vi } from 'vitest'
import { apiGet, apiGetReportCsv, apiImportSeats, apiPatch, apiPost } from './client'
import { newIdempotencyKey } from './idempotency'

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
  await expect(create('2031-03-18T09:30:00+08:00')).rejects.toMatchObject({ status: 400, detail: expect.stringContaining('已过') })
  await expect(create('2031-03-18T10:00:00+08:15')).rejects.toMatchObject({ status: 400, detail: expect.stringContaining('半点') })
  await expect(create('2031-02-30T10:00:00+08:00')).rejects.toMatchObject({ status: 400 })
  await expect(create('2031-03-18T10:00:00+08:00', 'seat_e1', 45)).rejects.toMatchObject({ status: 400, code: 'VALIDATION_FAILED' })
  await expect(create('2031-03-18T22:00:00+08:00')).rejects.toMatchObject({ status: 409, code: 'RULE_VIOLATION',
    problem: { violations: [expect.objectContaining({ code: 'SEAT_NOT_AVAILABLE' })] } })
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
    problem: { violations: [expect.objectContaining({ code: 'SEAT_NOT_AVAILABLE' })] } })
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
    problem: { violations: [expect.objectContaining({ code: 'SEAT_NOT_AVAILABLE' })] } })
  await expect(apiGet('/bookings/{booking_id}', { token, pathParams: { booking_id: prior.id } })).resolves.toMatchObject({ state: 'PENDING_CHECKIN' })
  await bookAt('seat_e2', '2032-03-18T10:00:00+08:00')
  const conflict = await bookAt('seat_e2', '2032-03-18T10:00:00+08:00').catch((error) => error)
  expect(conflict).toMatchObject({ status: 409, code: 'SEAT_TAKEN' })
  const alternatives = conflict.problem.alternatives as { zone: { id: string }; slot: { start: string; end: string }; reason: string }[]
  expect(alternatives.length).toBeGreaterThan(0)
  expect(alternatives.length).toBeLessThanOrEqual(3)
  for (const item of alternatives) {
    expect(item).toMatchObject({ probability: null, available: false, reason: expect.stringContaining('非预测') })
    const current = await apiGet('/zones/{zone_id}/seats', { token, pathParams: { zone_id: item.zone.id },
      query: { slot_start: item.slot.start, duration_minutes: '30' } })
    expect(current.seats.some(({ status }) => status === 'AVAILABLE')).toBe(true)
  }
  await apiPost('/admin/zones/{zone_id}/closures', {
    from: '2032-03-18T19:30:00+08:00', to: '2032-03-18T22:00:00+08:00', reason: '晚间检修',
  }, { token: admin, pathParams })
  await bookAt('seat_n1', '2032-03-18T19:30:00+08:00')
  await expect(bookAt('seat_n1', '2032-03-18T19:30:00+08:00')).rejects.toMatchObject({
    code: 'SEAT_TAKEN', detail: expect.stringContaining('暂无可用备选'), problem: { alternatives: [] },
  })
})
