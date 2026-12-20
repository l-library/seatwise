import { readSession } from '../auth/session'
import { shiftDate } from '../pages/time'
import type { components } from './schema'

type Schema = components['schemas']
type Booking = Schema['Booking']
type Session = Schema['AuthSession']
type Params = Schema['PolicyParams']
type Rule = Schema['CreditRule']
type Entry = Schema['CreditLedgerEntry']
type Evidence = Schema['AppealEvidence']
type ReportKey = Schema['ReportResponse']['report_key']
type Zone = Schema['Zone']
type ManagedSeat = Schema['ManagedSeat']
type Slot = Schema['Slot']
type ZoneStatus = NonNullable<Zone['status']>
type Facility = { zone: Zone; capacity: number; status: ZoneStatus; seats: ManagedSeat[]; closures?: Schema['Closure'][] }

const layouts = new Map<string, { version: number; image?: Schema['SeatLayout']['image']; file?: File; positions: Map<string, { x?: number; y?: number }> }>()
function layoutState(zoneId: string) {
  let state = layouts.get(zoneId)
  if (!state) { state = { version: 0, positions: new Map() }; layouts.set(zoneId, state) }
  return state
}
function layoutView(zoneId: string): Schema['SeatLayout'] {
  const state = layoutState(zoneId)
  return { version: state.version, image: state.image, seats: zones.get(zoneId)!.seats.map((seat) => ({ ...seat, ...state.positions.get(seat.id) })) }
}

const now = () => new Date().toISOString()
const day = (offset = 0) => new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai', dateStyle: 'short' })
  .format(new Date(Date.now() + offset * 86_400_000))
const id = (prefix: string) => `${prefix}_${crypto.randomUUID()}`
const base = '/api/v1'
const accounts = new Map<string, { role: Schema['Role']; name: string; enabled?: boolean; password?: string }>([
  ['student', { role: 'STUDENT', name: '李同学' }],
  ['student2', { role: 'STUDENT', name: '王同学' }],
  ['admin', { role: 'ADMIN', name: '陈管理员' }],
  ['operator', { role: 'OPERATOR', name: '周运维' }],
])
const sessions = new Map<string, Session>()
let canRestoreSession = true
const replay = new Map<string, { owner: string; fingerprint: string; response: Response }>()
const zones = new Map<string, Facility>([
  ['zn_east', { zone: { id: 'zn_east', name: '东区', open_from: '08:00', open_to: '22:00', seat_total: 3, seat_available: 2, capacity: 12, status: 'ACTIVE' }, capacity: 12, status: 'ACTIVE', seats: [
    { id: 'seat_e1', label: 'E-01', status: 'ACTIVE' }, { id: 'seat_e2', label: 'E-02', status: 'ACTIVE' }, { id: 'seat_e3', label: 'E-03', status: 'DISABLED' },
  ] }],
  ['zn_north', { zone: { id: 'zn_north', name: '北区', open_from: '09:00', open_to: '20:00', seat_total: 1, seat_available: 1, capacity: 8, status: 'ACTIVE' }, capacity: 8, status: 'ACTIVE', seats: [
    { id: 'seat_n1', label: 'N-01', status: 'ACTIVE' },
  ] }],
])
type DemoDevice = { id: string; code: string; zoneId: string; secret: string }
const devices = new Map<string, DemoDevice>([
  ['terminal-demo', { id: 'dev_demo_east', code: 'terminal-demo', zoneId: 'zn_east', secret: 'demo-device-secret' }],
  ['terminal-north', { id: 'dev_demo_north', code: 'terminal-north', zoneId: 'zn_north', secret: 'demo-device-secret' }],
])
const revokedDeviceTokens = new Set<string>()
function deviceView(device: DemoDevice): Schema['DeviceSummary'] {
  return { id: device.id, device_code: device.code, zone: { id: device.zoneId, name: zones.get(device.zoneId)?.zone.name ?? device.zoneId } }
}
function deviceFromRequest(headers: Headers): { device: DemoDevice } | { response: Response } {
  if (headers.get('Authorization')?.trim()) return { response: problem(401, 'UNAUTHENTICATED', '设备接口不接受用户登录态。') }
  const token = headers.get('X-Device-Token')?.trim()
  if (!token || revokedDeviceTokens.has(token)) return { response: problem(401, 'UNAUTHENTICATED', '设备认证失败，请重新登录。') }
  const [prefix, codePart, expiresPart] = token.split('.')
  const device = prefix === 'demo-device' && codePart ? devices.get(decodeURIComponent(codePart)) : undefined
  const expires = Number(expiresPart)
  if (!device || !Number.isFinite(expires) || expires <= Date.now()) return { response: problem(401, 'UNAUTHENTICATED', '设备认证失败，请重新登录。') }
  return { device }
}
function deviceMock(path: string, method: string, headers: Headers, payload: Record<string, unknown>): Response {
  if (method === 'POST' && path === '/device/auth/login') {
    if (headers.get('Authorization')?.trim()) return problem(401, 'UNAUTHENTICATED', '设备接口不接受用户登录态。')
    const code = payload.device_code
    const secret = payload.secret
    if (!text(code) || typeof secret !== 'string' || !secret || code.trim().length > 64 || secret.length > 200) {
      return invalid('设备代码和密钥不能为空，且长度不能超限。')
    }
    const device = devices.get(code.trim())
    if (!device || device.secret !== secret) return problem(401, 'UNAUTHENTICATED', '设备代码或密钥错误。')
    const expiresAt = Date.now() + 12 * 3_600_000
    const token = `demo-device.${encodeURIComponent(device.code)}.${expiresAt}.${crypto.randomUUID()}`
    return json<Schema['DeviceSession']>({ device_token: token, expires_at: new Date(expiresAt).toISOString(), device: deviceView(device) })
  }
  const auth = deviceFromRequest(headers)
  if ('response' in auth) return auth.response
  if (method === 'POST' && path === '/device/auth/logout') {
    const token = headers.get('X-Device-Token')?.trim()
    if (token) revokedDeviceTokens.add(token)
    return new Response(null, { status: 204 })
  }
  if (method === 'POST' && path === '/device/qr-token') {
    const issuedAt = Date.now()
    const expiresAt = issuedAt + 60_000
    const qrToken = `SWQR1.mock.${auth.device.zoneId}.${expiresAt}.${crypto.randomUUID()}`
    return json<Schema['DeviceQrToken']>({ qr_token: qrToken, issued_at: new Date(issuedAt).toISOString(), expires_at: new Date(expiresAt).toISOString(), ttl_seconds: 60, zone: deviceView(auth.device).zone })
  }
  return missing()
}
function mockQrToken(token: string): { zoneId: string; expiresAt: number } | undefined {
  const [prefix, kind, zoneId, expiresPart] = token.split('.')
  const expiresAt = Number(expiresPart)
  if (prefix !== 'SWQR1' || kind !== 'mock' || !zoneId || !Number.isFinite(expiresAt) || token.split('.').length !== 5) return undefined
  return { zoneId, expiresAt }
}

const rules: Rule[] = [
  { code: 'R_NO_SHOW', description: '超过宽限期未签到', delta: -5, window_days: 180, appealable: true },
  { code: 'R_AWAY_TIMEOUT', description: '暂离超时未返回', delta: -2, window_days: 180, appealable: true },
  { code: 'R_CHECK_OUT', description: '主动离座释放', delta: 1, window_days: 180, appealable: false },
  { code: 'R_SESSION_END', description: '时段结束正常结算', delta: 0, window_days: 180, appealable: false },
  { code: 'R_USER_CANCEL', description: '取消预约', delta: 0, window_days: 180, appealable: false },
]
const policies = new Map<number, { summary: Schema['PolicySummary']; params: Params }>([[12, {
  summary: { policy_version: 12, status: 'ACTIVE', effective_at: now(), effective_by: 'admin', reason: '当前生效版本' },
  params: {
    grace_period_minutes: 15, max_booking_minutes: { single: 240, daily: 480 }, credit_threshold: 60,
    oversell_ratio_max: 0.05, waitlist_capacity_per_slot: 20, waitlist_confirm_timeout_minutes: 10,
    credit_priority_tiers: [{ min_score: 95, advance_booking_hours: 72 }, { min_score: 85, advance_booking_hours: 48 }],
    peak_rotation_interval_minutes: 120, credit_rule_deltas: {},
  },
}]])
let activeVersion = 12
const activePolicy = () => policies.get(activeVersion)!
const resolveRules = (params: Params) => rules.map((rule) => ({ ...rule, delta: params.credit_rule_deltas?.[rule.code] ?? rule.delta }))
const bookings = new Map<string, { owner: string; value: Booking }>()
const appeals = new Map<string, { owner: string; value: Schema['Appeal']; evidence?: Evidence }>()
const ledger = new Map<string, { owner: string; value: Entry; rule: Rule }>()
const initialEvent = `${day(-1)}T10:16:00+08:00`
const initialEntry: Entry = { id: 'cle_demo_no_show', occurred_at: initialEvent, rule_code: 'R_NO_SHOW', reason_code: 'NO_SHOW',
  delta: -5, score_after: 95, booking_id: 'bkg_demo_no_show', policy_version: 12, description: '超过当时 15 分钟宽限期，未完成签到', appealable: true }
ledger.set(initialEntry.id, { owner: 'student', value: initialEntry, rule: { ...rules[0] } })

function actions(state: Booking['state']): Booking['actions'] {
  return { can_check_in: state === 'PENDING_CHECKIN', can_away: state === 'IN_USE',
    can_release: state === 'IN_USE' || state === 'AWAY', can_cancel: state === 'PENDING_CHECKIN' }
}
bookings.set('bkg_demo_no_show', { owner: 'student', value: {
  id: 'bkg_demo_no_show', zone: { id: 'zn_east', name: '东区' }, seat: { id: 'seat_e1', label: 'E-01' },
  slot: { start: `${day(-1)}T10:00:00+08:00`, end: `${day(-1)}T11:00:00+08:00` }, state: 'NO_SHOW',
  settle_reason: 'NO_SHOW', policy_version: 12, created_at: `${day(-1)}T09:00:00+08:00`, actions: actions('NO_SHOW'),
} })

function managedUser(username: string): Schema['ManagedUser'] {
  const account = accounts.get(username)!
  return { id: username, username, display_name: account.name, role: account.role, enabled: account.enabled !== false }
}
function userWrite(owner: string, path: string, payload: Record<string, unknown>): Response {
  if (path === '/admin/users') {
    const username = typeof payload.username === 'string' ? payload.username.trim().toLowerCase() : ''
    const display = typeof payload.display_name === 'string' ? payload.display_name.trim() : ''
    const password = payload.password
    if (!/^[a-z0-9_.-]{1,64}$/.test(username) || !display || display.length > 100
      || typeof password !== 'string' || !password.trim() || password.length < 12 || password.length > 200) return invalid('请输入有效账号、展示名及 12–200 字符的初始密码。')
    if (accounts.has(username)) return invalid('该账号已存在，请使用其他账号。')
    accounts.set(username, { role: 'STUDENT', name: display, password, enabled: true })
    return json(managedUser(username), 201)
  }
  const username = decodeURIComponent(path.slice('/admin/users/'.length))
  const account = accounts.get(username)
  if (typeof payload.enabled !== 'boolean' || !text(payload.reason) || payload.reason.trim().length > 500) return invalid('启停状态与 1–500 字符的操作理由必填。')
  if (!account) return missing()
  if (!payload.enabled && (username === owner || account.role === 'ADMIN'
    && [...accounts.values()].filter((item) => item.role === 'ADMIN' && item.enabled !== false).length <= 1)) return invalid('不能停用自己或最后一个启用的管理员。')
  account.enabled = payload.enabled
  if (!account.enabled) for (const [token, session] of sessions) if (session.user.id === username) sessions.delete(token)
  return json(managedUser(username))
}

function json<T>(data: T, status = 200) {
  return Response.json(data, { status })
}
function problem(status: number, code: Schema['ErrorCode'], detail: string, extras: Partial<Schema['Problem']> = {}) {
  const title: Partial<Record<Schema['ErrorCode'], string>> = {
    UNAUTHENTICATED: '身份验证失败', FORBIDDEN: '无权操作', NOT_FOUND: '未找到资源', SEAT_TAKEN: '座位已被占用',
    RULE_VIOLATION: '未通过预约规则', SEAT_CODE_INVALID: '座位码无效', BOOKING_STATE_CONFLICT: '预约状态已变化',
    APPEAL_ALREADY_OPEN: '已有未处理申诉', CONFIRMATION_REQUIRED: '需要二次确认',
    QR_TOKEN_INVALID: '签到二维码无效', QR_TOKEN_EXPIRED: '签到二维码已过期', QR_TOKEN_ZONE_MISMATCH: '签到二维码不属于该区域',
  }
  const value: Schema['Problem'] = { type: `https://seatwise.local/problems/${code.toLowerCase().replaceAll('_', '-')}`,
    title: title[code] ?? '请求未通过校验', status, code, detail, trace_id: id('demo'), ...extras }
  return Response.json(value, { status, headers: { 'Content-Type': 'application/problem+json' } })
}
const invalid = (detail: string) => problem(400, 'VALIDATION_FAILED', detail)
const missing = () => problem(404, 'NOT_FOUND', '未找到该资源。')
const forbidden = () => problem(403, 'FORBIDDEN', '该账号无权访问此资源。')
const score = (owner: string) => 100 + [...ledger.values()].reduce((sum, item) => sum + (item.owner === owner ? item.value.delta : 0), 0)
const canAppeal = (entry: Entry) => entry.appealable && ![...ledger.values()].some(({ value }) => value.reversal_of === entry.id)
function bookingView(booking: Booking): Booking {
  const { credit_entries: _previous, ...rest } = booking
  const reversed = new Set([...ledger.values()].flatMap(({ value }) => value.reversal_of ? [value.reversal_of] : []))
  const creditEntries = [...ledger.values()]
    .filter(({ value }) => value.booking_id === booking.id && !value.reversal_of)
    .map(({ value }) => {
      const latestAppeal = [...appeals.values()].filter(({ value: appeal }) => appeal.ledger_entry_id === value.id).at(-1)
      const isReversed = reversed.has(value.id)
      return {
        id: value.id,
        occurred_at: value.occurred_at,
        reason_code: value.reason_code,
        delta: value.delta,
        ...(value.description === undefined ? {} : { description: value.description }),
        reversed: isReversed,
        appealable: value.appealable && !isReversed,
        ...(latestAppeal ? { appeal_status: latestAppeal.value.status } : {}),
      }
    })
    .reverse()
  return { ...rest, credit_entries: creditEntries }
}
function listPage<T>(items: T[], search: URLSearchParams) {
  const page = Number(search.get('page') ?? 0)
  const size = Number(search.get('size') ?? 20)
  if (!Number.isSafeInteger(page) || page < 0 || !Number.isSafeInteger(size) || size < 1 || size > 100) return invalid('分页参数无效。')
  return json({ items: items.slice(page * size, (page + 1) * size), page, size, total: items.length })
}
function record(value: unknown): value is Record<string, unknown> {
  return value != null && typeof value === 'object' && !Array.isArray(value)
}
function text(value: unknown): value is string { return typeof value === 'string' && value.trim().length > 0 }
function int(value: unknown): value is number { return typeof value === 'number' && Number.isSafeInteger(value) }
const validClock = (value: unknown): value is string => typeof value === 'string' && /^(?:[01]\d|2[0-3]):[0-5]\d$/.test(value)
const uuid7 = /^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i

const shanghaiIso = (epoch: number) => new Date(epoch + 8 * 3_600_000).toISOString().replace('Z', '+08:00')
function dateTime(value: unknown): value is string {
  return typeof value === 'string' && /^\d{4}-\d{2}-\d{2}T(?:[01]\d|2[0-3]):[0-5]\d:[0-5]\d(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$/.test(value) &&
    calendarDate(value.slice(0, 10)) && Number.isFinite(Date.parse(value))
}
function slotFrom(start: unknown, minutes: unknown): Slot | undefined {
  if (!dateTime(start) || !int(minutes) || minutes < 30 || minutes % 30) return
  const epoch = Date.parse(start)
  const end = epoch + minutes * 60_000
  if (epoch % 1_800_000 || !Number.isFinite(new Date(end + 8 * 3_600_000).valueOf()) || !/^00(?:\.0+)?$/.test(start.slice(17).split(/[Z+-]/)[0])) return
  return { start: shanghaiIso(epoch), end: shanghaiIso(end) }
}
const overlaps = (first: Slot, second: Slot) => Date.parse(first.start) < Date.parse(second.end) && Date.parse(second.start) < Date.parse(first.end)
function venueOpen({ zone, status, closures }: Facility, slot: Slot) {
  if (status === 'CLOSED') return false
  const start = Date.parse(slot.start)
  const end = Date.parse(slot.end)
  const date = shanghaiIso(start).slice(0, 10)
  const open = Date.parse(`${date}T${zone.open_from}:00+08:00`)
  const close = Date.parse(`${date}T${zone.open_to}:00+08:00`)
  return start >= open && end <= close &&
    !closures?.some(({ from, to }) => overlaps(slot, { start: from, end: to }))
}
function seatAlternatives(facility: Facility, slot: Slot): Schema['SeatAlternative'][] {
  return facility.seats
    .filter((seat) => seat.status === 'ACTIVE' && !occupied(seat.id, slot))
    .slice(0, 3)
    .map((seat) => ({
      id: seat.id,
      label: seat.label,
      zone: { id: facility.zone.id, name: facility.zone.name },
      status: 'AVAILABLE',
    }))
}
export function minutesInShanghaiDay(slot: Slot, date: string): number {
  const from = Date.parse(`${date}T00:00:00+08:00`)
  return Math.max(0, Math.min(Date.parse(slot.end), from + 86_400_000) - Math.max(Date.parse(slot.start), from)) / 60_000
}
function occupied(seatId: string, slot: Schema['Slot']) {
  return [...bookings.values()].some(({ value }) => value.seat.id === seatId &&
    (value.state === 'PENDING_CHECKIN' || value.state === 'IN_USE' || value.state === 'AWAY') &&
    Date.parse(value.slot.start) < Date.parse(slot.end) && Date.parse(slot.start) < Date.parse(value.slot.end))
}
function seatView(seat: ManagedSeat, open: boolean, slot?: Schema['Slot']): Schema['Seat'] {
  return { id: seat.id, label: seat.label,
    status: !open || seat.status === 'DISABLED' ? 'CLOSED' : slot && occupied(seat.id, slot) ? 'BOOKED' : 'AVAILABLE' }
}
function ledgerBooking(booking: Booking, owner: string) {
  const rule = { ...rules[2], delta: policies.get(booking.policy_version)?.params.credit_rule_deltas?.[rules[2].code] ?? rules[2].delta }
  const value: Entry = { id: id('cle'), occurred_at: now(), rule_code: rule.code, reason_code: 'CHECK_OUT', delta: rule.delta,
    score_after: score(owner) + rule.delta, booking_id: booking.id, policy_version: booking.policy_version, description: rule.description, appealable: false }
  ledger.set(value.id, { owner, value, rule })
  return value.delta
}
function bookingWrite(owner: string, path: string, payload: Record<string, unknown>) {
  if (path === '/bookings') {
    const slot = slotFrom(payload.slot_start, payload.duration_minutes)
    const facility = [...zones.values()].find((item) => item.seats.some((seat) => seat.id === payload.seat_id))
    const seat = facility?.seats.find((item) => item.id === payload.seat_id)
    if (!slot || !facility || !seat) return invalid('座位或半小时时段无效。请选择北京时间的整点或半点。')
    if (Date.parse(slot.start) < Date.now()) return problem(409, 'RULE_VIOLATION', '预约开始时间已过，请选择之后的时段。', {
      violations: [{ code: 'SLOT_EXPIRED', message: '请选择尚未开始的时段。' }],
    })
    const policy = activePolicy().params
    const duration = Number(payload.duration_minutes)
    const date = shanghaiIso(Date.parse(slot.start)).slice(0, 10)
    const bookedMinutes = [...bookings.values()].filter((item) => item.owner === owner && item.value.state !== 'CANCELLED')
      .reduce((minutes, { value }) => minutes + minutesInShanghaiDay(value.slot, date), 0)
    const violation: [Schema['Violation']['code'], string] | undefined = seat.status !== 'ACTIVE' ? ['SEAT_NOT_AVAILABLE', '该座位已停用，请选择其他座位。']
      : !venueOpen(facility, slot) ? ['ZONE_CLOSED', '所选时段不开放（含临时闭馆），请选择其他时段。']
      : duration > (policy.max_booking_minutes?.single ?? Infinity) ? ['DURATION_EXCEEDED', '超出单次预约时长上限。']
      : duration + bookedMinutes > (policy.max_booking_minutes?.daily ?? Infinity) ? ['DAILY_LIMIT_EXCEEDED', '超出当日预约时长上限。']
      : score(owner) < (policy.credit_threshold ?? 0) ? ['CREDIT_TOO_LOW', '本人信用分未达到当前政策阈值。'] : undefined
    if (violation) return problem(409, 'RULE_VIOLATION', violation[1], { violations: [{ code: violation[0], message: violation[1] }] })
    if (occupied(seat.id, slot)) {
      const options = seatAlternatives(facility, slot)
      return problem(409, 'SEAT_TAKEN', options.length ? '该座位已被占用。请选择可用备选或重新查看座位。' :
        '该座位已被占用，附近时段暂无可用备选。请更换区域或时段。', { alternatives: options })
    }
    const grace = policy.grace_period_minutes ?? 15
    const value: Booking = { id: id('bkg'), zone: { id: facility.zone.id, name: facility.zone.name }, seat: { id: seat.id, label: seat.label },
      slot, state: 'PENDING_CHECKIN', policy_version: activeVersion, created_at: now(), grace_period_minutes: grace,
      check_in_deadline: new Date(Date.parse(slot.start) + grace * 60_000).toISOString(), actions: actions('PENDING_CHECKIN') }
    bookings.set(value.id, { owner, value })
    return json(bookingView(value), 201)
  }
  const [, , bookingId, action] = path.split('/')
  const booking = bookings.get(bookingId)
  if (!booking) return missing()
  if (booking.owner !== owner) return forbidden()
  const value = booking.value
  let next: Booking | undefined
  if (action === 'check-in' && value.actions.can_check_in) {
    const timestamp = Date.now()
    if (timestamp < Date.parse(value.slot.start) || timestamp >= Math.min(Date.parse(value.slot.end), Date.parse(value.check_in_deadline!))) {
      const detail = timestamp < Date.parse(value.slot.start) ? '尚未到预约开始时间，请于开始后在宽限期内签到。' : '已超过该预约的签到宽限期，不能签到。请重新找座。'
      return problem(409, 'BOOKING_STATE_CONFLICT', detail, { current_state: value.state })
    }
    const hasSeatCode = typeof payload.seat_code === 'string' && payload.seat_code.trim() !== ''
    const hasQrToken = typeof payload.qr_token === 'string' && payload.qr_token.trim() !== ''
    if (hasSeatCode === hasQrToken) return invalid(hasSeatCode ? 'seat_code and qr_token cannot both be provided' : 'seat_code or qr_token is required')
    if (hasSeatCode) {
      if (payload.seat_code !== `demo-${value.seat.label}`) return problem(409, 'SEAT_CODE_INVALID', '座位码不正确，请核对后重试。')
    } else {
      const qr = mockQrToken(String(payload.qr_token).trim())
      if (!qr) return problem(409, 'QR_TOKEN_INVALID', '签到二维码无效。')
      if (qr.expiresAt <= timestamp) return problem(409, 'QR_TOKEN_EXPIRED', '签到二维码已过期，请重新扫码。')
      if (qr.zoneId !== value.zone.id) return problem(409, 'QR_TOKEN_ZONE_MISMATCH', '签到二维码不属于该预约区域。')
    }
    next = { ...value, state: 'IN_USE' }
  } else if (action === 'release' && value.actions.can_release) {
    ledgerBooking(value, owner)
    next = { ...value, state: 'FINISHED', settle_reason: 'CHECK_OUT' }
  }
  else if (action === 'cancel' && value.actions.can_cancel) next = { ...value, state: 'CANCELLED', settle_reason: 'USER_CANCEL' }
  else if (action === 'away' && value.actions.can_away) next = { ...value, state: 'AWAY' }
  else if (action === 'return' && value.state === 'AWAY') next = { ...value, state: 'IN_USE' }
  if (!next) return problem(409, 'BOOKING_STATE_CONFLICT', '该操作不适用于当前预约状态。', { current_state: value.state })
  next.actions = actions(next.state)
  booking.value = next
  return json(bookingView(next))
}

function appealWrite(owner: string, path: string, payload: Record<string, unknown>) {
  if (path === '/appeals') {
    const { ledger_entry_id, reason_type, description } = payload
    if (!text(ledger_entry_id) || (reason_type !== 'SYSTEM_ERROR' && reason_type !== 'EXEMPTION' && reason_type !== 'OTHER') || !text(description)) return invalid('申诉字段不完整。')
    const item = ledger.get(ledger_entry_id)
    if (!item) return missing()
    if (item.owner !== owner || !canAppeal(item.value)) return forbidden()
    const previous = [...appeals.values()].find(({ value }) => value.ledger_entry_id === ledger_entry_id && value.status === 'OPEN')
    if (previous) return problem(409, 'APPEAL_ALREADY_OPEN', '此记录已有未结申诉。', { appeal_id: previous.value.id })
    const value: Schema['Appeal'] = { id: id('ap'), ledger_entry_id, reason_type, description, status: 'OPEN', created_at: now() }
    const entry = item.value
    const evidence: Evidence | undefined = entry.policy_version === undefined ? undefined : {
      occurred_at: entry.occurred_at, reason_code: entry.reason_code, delta: entry.delta, policy_version: entry.policy_version,
      description: entry.description, rule_snapshot: { ...item.rule },
    }
    appeals.set(value.id, { owner, value, evidence })
    return json(value, 201)
  }
  const item = appeals.get(path.split('/')[3])
  if (!item) return missing()
  const { decision, reply, confirm } = payload
  if ((decision !== 'REVERSE' && decision !== 'REJECT') || !text(reply)) return invalid('请填写裁决与回复。')
  if (confirm !== true) return problem(400, 'CONFIRMATION_REQUIRED', '裁决前需要明确确认。')
  if (item.value.status !== 'OPEN') return problem(409, 'BOOKING_STATE_CONFLICT', '工单已结案，不能重复裁决。')
  if (decision === 'REVERSE') {
    const original = ledger.get(item.value.ledger_entry_id)!
    const record: Entry = { ...original.value, id: id('cle'), occurred_at: now(), delta: -original.value.delta,
      score_after: score(item.owner) - original.value.delta, description: `申诉冲正：${reply}`,
      reversal_of: original.value.id, appealable: false }
    ledger.set(record.id, { owner: item.owner, value: record, rule: original.rule })
  }
  item.value = { ...item.value, status: decision === 'REVERSE' ? 'REVERSED' : 'REJECTED', decision, reply, decided_by: owner, decided_at: now() }
  return json(item.value)
}

function facilityWrite(path: string, payload: Record<string, unknown>) {
  if (!text(payload.reason)) return invalid('维护理由必填。')
  if (path.startsWith('/admin/seats/')) {
    const seat = [...zones.values()].flatMap((item) => item.seats).find((item) => item.id === path.split('/')[3])
    if (!seat) return missing()
    if (payload.status === 'ACTIVE' || payload.status === 'AVAILABLE') seat.status = 'ACTIVE'
    else if (payload.status === 'DISABLED' || payload.status === 'CLOSED') seat.status = 'DISABLED'
    else return invalid('只能启用或停用座位，不能人工设置占用。')
    const facility = [...zones.values()].find((item) => item.seats.includes(seat))!
    layoutState(facility.zone.id).version++
    return json(seatView(seat, true))
  }
  const current = zones.get(path.split('/')[3])
  if (path !== '/admin/zones' && !current) return missing()
  if (current && path.endsWith('/closures')) {
    const { from, to } = payload
    if (!dateTime(from) || !dateTime(to) || Date.parse(from) >= Date.parse(to)) return invalid('请填写有效的闭馆起止时间，且结束晚于开始。')
    const closure: Schema['Closure'] = { id: id('closure'), from, to, reason: payload.reason.trim() }
    const closures = current.closures ??= []
    closures.push(closure)
    return json(closure, 201)
  }
  const name = payload.name ?? current?.zone.name
  const openFrom = payload.open_from ?? current?.zone.open_from
  const openTo = payload.open_to ?? current?.zone.open_to
  const capacity = payload.capacity === undefined ? current?.capacity : payload.capacity
  const status = current && payload.status !== undefined ? payload.status : current?.status ?? 'ACTIVE'
  if (!text(name) || !validClock(openFrom) || !validClock(openTo) || openFrom >= openTo || !int(capacity) || capacity < 1) return invalid('区域名称、容量或开放时段无效。')
  if (status !== 'ACTIVE' && status !== 'CLOSED') return invalid('区域状态仅接受 ACTIVE 或 CLOSED。')
  const seats = current?.seats ?? []
  const zone: Zone = { id: current?.zone.id ?? id('zn'), name: name.trim(), open_from: openFrom, open_to: openTo,
    seat_total: seats.length, seat_available: status === 'CLOSED' ? 0 : seats.filter((seat) => seat.status === 'ACTIVE').length,
    capacity, status: status as ZoneStatus }
  zones.set(zone.id, { ...current, zone, seats, capacity, status })
  if (current) layoutState(zone.id).version++
  return json(zone, current ? 200 : 201)
}

function readCsv(file: File): Promise<string> {
  return new Promise((resolve) => {
    const reader = new FileReader()
    reader.onload = () => resolve(typeof reader.result === 'string' ? reader.result : '')
    reader.onerror = () => resolve('')
    reader.readAsText(file)
  })
}

function importSeats(zoneId: string, csv: string) {
  const facility = zones.get(zoneId)
  if (!facility) return missing()
  const [header, ...rows] = csv.replace(/^\uFEFF/, '').split(/\r\n|\n|\r/)
  if (!/^\s*(?:label|"label")\s*$/.test(header)) return invalid('CSV 第一行必须是 label，之后每行填写一个座位号。')
  if (!rows.some((row) => row.trim())) return invalid('CSV 没有座位数据。')
  const result: Schema['SeatImportResult'] = { imported: 0, skipped: 0, errors: [] }
  const labels = new Set(facility.seats.map(({ label }) => label))
  rows.forEach((row, index) => {
    const cell = row.trim()
    if (!cell) return
    const label = (/^"(?:[^"]|"")*"$/.test(cell) ? cell.slice(1, -1).replaceAll('""', '"') : /^[^",]+$/.test(cell) ? cell : '').trim()
    const message = !label ? '该行需要一个非空座位号。' : labels.has(label) ? '重复座位号。' :
      facility.seats.length >= facility.capacity ? '已达到区域容量。' : undefined
    if (message) {
      result.skipped++
      result.errors.push({ line: index + 2, message })
    } else {
      facility.seats.push({ id: id('seat'), label, status: 'ACTIVE' })
      labels.add(label)
      result.imported++
    }
  })
  facility.zone.seat_total = facility.seats.length
  facility.zone.seat_available = facility.status === 'CLOSED' ? 0 : facility.seats.filter((seat) => seat.status === 'ACTIVE').length
  if (result.imported) layoutState(zoneId).version++
  return json(result)
}

async function layoutWrite(zoneId: string, fields: FormData, session: Session, key: string) {
  const facility = zones.get(zoneId)
  if (!facility) return missing()
  const raw = fields.get('layout')
  if (typeof raw !== 'string') return invalid('布局数据必填。')
  let payload: unknown
  try { payload = JSON.parse(raw) } catch { return invalid('布局不是合法 JSON。') }
  if (!record(payload) || !text(payload.reason) || payload.reason.trim().length > 500 || !int(payload.version) || !Array.isArray(payload.seats)) return invalid('版本、座位及理由必填。')
  const upload = fields.get('image')
  let dataUrl = ''
  if (upload instanceof File) {
    if (!upload.size || upload.size > 10 * 1024 * 1024 || !['image/png', 'image/jpeg', 'image/webp'].includes(upload.type)) return invalid('图片格式或大小无效。')
    dataUrl = await new Promise<string>((resolve, reject) => {
      const reader = new FileReader()
      reader.onload = () => resolve(String(reader.result))
      reader.onerror = reject
      reader.readAsDataURL(upload)
    })
  }
  const fingerprint = JSON.stringify(['layout', zoneId, raw, dataUrl])
  const prior = replay.get(key)
  if (prior) {
    if (prior.owner !== session.user.id) return forbidden()
    if (prior.fingerprint !== fingerprint) return invalid('相同幂等键不能用于不同内容。')
    const response = prior.response.clone()
    const headers = new Headers(response.headers)
    headers.set('Idempotent-Replay', 'true')
    return new Response(response.body, { status: response.status, headers })
  }
  const state = layoutState(zoneId)
  if (state.version !== payload.version) return problem(409, 'LAYOUT_CONFLICT', '区域座位已被其他维护操作修改，本地编辑仍保留。')
  let image = state.image
  if (dataUrl && upload instanceof File) {
    const decoded = new Image()
    decoded.src = dataUrl
    try { await decoded.decode() } catch { return invalid('图片损坏或无法读取。') }
    if (!decoded.naturalWidth || decoded.naturalWidth * decoded.naturalHeight > 20_000_000) return invalid('图片不得超过 2000 万像素。')
    image = { width: decoded.naturalWidth, height: decoded.naturalHeight, media_type: upload.type as NonNullable<typeof image>['media_type'] }
  }
  // Image decoding may yield; recheck immediately before the synchronous commit.
  if (state.version !== payload.version) return problem(409, 'LAYOUT_CONFLICT', '区域座位已被修改。')
  const names = new Set<string>(), ids = new Set<string>()
  const next: Schema['LayoutSeat'][] = []
  for (const value of payload.seats) {
    if (!record(value) || !text(value.label) || value.label.trim().length > 32 || names.has(value.label.trim().toLowerCase())) return invalid('座位名称须为 1–32 字符且唯一。')
    names.add(value.label.trim().toLowerCase())
    const existing = facility.seats.find((seat) => seat.id === value.id)
    if (value.id !== undefined && (!existing || ids.has(String(value.id)))) return invalid('座位 ID 重复或不属于本区域。')
    if (existing) ids.add(existing.id)
    const { x, y } = value
    if ((x === undefined) !== (y === undefined) || x !== undefined && (!image || typeof x !== 'number' || typeof y !== 'number' || !Number.isFinite(x) || !Number.isFinite(y) || x < 0 || x > 1 || y < 0 || y > 1)) return invalid('坐标必须同时为空或位于图片内。')
    next.push({ id: existing?.id ?? id('seat'), label: value.label.trim(), status: existing?.status ?? 'ACTIVE',
      ...(typeof x === 'number' && typeof y === 'number' ? { x, y } : {}) })
  }
  if (ids.size !== facility.seats.length) return invalid('不可删除已有座位，请移除标点或停用。')
  facility.seats = next.map(({ id, label, status }) => ({ id, label, status }))
  facility.zone.seat_total = next.filter((seat) => seat.status === 'ACTIVE').length
  state.positions = new Map(next.map(({ id, x, y }) => [id, { x, y }]))
  state.image = image
  if (upload instanceof File) state.file = upload
  state.version++
  for (const { value } of bookings.values()) {
    const seat = next.find((seat) => seat.id === value.seat.id)
    if (seat) value.seat.label = seat.label
  }
  const response = json(layoutView(zoneId))
  replay.set(key, { owner: session.user.id, fingerprint, response: response.clone() })
  return response
}

function policyWrite(owner: string, path: string, payload: Record<string, unknown>) {
  if (!text(payload.reason)) return invalid('政策变更理由必填。')
  if (path === '/policies') {
    const changes = payload.params
    if (!record(changes)) return invalid('草稿参数必填。')
    const reason = payload.reason
    const previous = activePolicy().params
    if (Object.keys(changes).some((key) => !Object.hasOwn(previous, key))) return invalid('存在未声明的政策参数。')
    const deltas: [string, number][] = []
    if (changes.credit_rule_deltas !== undefined) {
      if (!record(changes.credit_rule_deltas)) return invalid('计分规则必须为代码到整数分值的映射。')
      for (const [code, delta] of Object.entries(changes.credit_rule_deltas)) {
        if (!rules.some((rule) => rule.code === code) || !int(delta)) return invalid('计分规则必须来自规则目录且分值必须为整数。')
        deltas.push([code, delta])
      }
    }
    const grace = changes.grace_period_minutes ?? previous.grace_period_minutes
    if (!int(grace) || grace < 5 || grace > 30) return problem(400, 'POLICY_PARAM_OUT_OF_RANGE', '宽限期须为 5–30 分钟。', {
      errors: [{ field: 'grace_period_minutes', message: '宽限期须为 5–30 分钟。' }],
    })
    const { max_booking_minutes: limits, credit_threshold: threshold, oversell_ratio_max: ratio,
      waitlist_capacity_per_slot: capacity, waitlist_confirm_timeout_minutes: timeout,
      credit_priority_tiers: tiers, peak_rotation_interval_minutes: rotation } = changes
    if ((limits !== undefined && (!record(limits) || !int(limits.single) || !int(limits.daily) ||
      limits.single < 30 || limits.daily < limits.single || limits.single % 30 !== 0 || limits.daily % 30 !== 0)) ||
      (threshold !== undefined && !int(threshold)) ||
      (ratio !== undefined && (typeof ratio !== 'number' || !Number.isFinite(ratio) || ratio < 0 || ratio > 1)) ||
      (capacity !== undefined && (!int(capacity) || capacity < 0)) ||
      (timeout !== undefined && (!int(timeout) || timeout < 1)) ||
      (rotation !== undefined && (!int(rotation) || rotation < 1)) ||
      (tiers !== undefined && (!Array.isArray(tiers) || tiers.some((tier: unknown) => !record(tier) ||
        !int(tier.min_score) || !int(tier.advance_booking_hours) || tier.advance_booking_hours < 0)))) {
      return problem(400, 'POLICY_PARAM_OUT_OF_RANGE', '请核对政策参数的数值类型和允许范围。')
    }
    const version = Math.max(...policies.keys()) + 1
    const params: Params = { ...previous, ...changes, credit_rule_deltas: { ...previous.credit_rule_deltas, ...Object.fromEntries(deltas) } }
    policies.set(version, { params, summary: { policy_version: version, status: 'DRAFT', created_at: now(), reason } })
    return json<Schema['PolicyDraftResponse']>({ policy_version: version, status: 'DRAFT' }, 201)
  }
  if (payload.confirm !== true) return problem(400, 'CONFIRMATION_REQUIRED', '切换前需要确认。')
  const version = Number(path.split('/')[2])
  const target = policies.get(version)
  if (!target) return missing()
  activePolicy().summary.status = 'RETIRED'
  activeVersion = version
  const effective_at = now()
  Object.assign(target.summary, { status: 'ACTIVE', effective_at, effective_by: owner })
  return json<Schema['PolicyActivateResponse']>({ policy_version: version, status: 'ACTIVE', effective_at })
}

const demoGroups = [
  { zone: 'zn_east', offset: -1, people: 6, utilization: 0.71, waste: 48, violation: 7,
    floors: [{ people: 6, utilization: 0.8 }, { people: 6, utilization: 0.6 }] },
  { zone: 'zn_north', offset: -1, people: 4, utilization: 0.56, waste: 73, violation: 4,
    floors: [{ people: 4, utilization: 0.7 }, { people: 4, utilization: 0.28 }] },
  { zone: 'zn_east', offset: -2, people: 8, utilization: 0.67, waste: 62, violation: 9,
    floors: [{ people: 8, utilization: 0.72 }, { people: 8, utilization: 0.64 }] },
]
const reportKeys: ReadonlySet<string> = new Set<ReportKey>(['utilization', 'waste', 'violation'])
const reportKey = (value: string): value is ReportKey => reportKeys.has(value)
const calendarDate = (value: string) => /^\d{4}-\d{2}-\d{2}$/.test(value) && Number.isFinite(Date.parse(value)) && new Date(value).toISOString().slice(0, 10) === value
function aggregates(path: string, search: URLSearchParams) {
  const window = { from: search.get('from') ?? day(-7), to: search.get('to') ?? day() }
  if (!calendarDate(window.from) || !calendarDate(window.to) || window.from >= window.to) return invalid('统计日期范围无效。')
  const zone = search.get('zone_id')
  const groups = demoGroups.filter((group) => group.people >= 5 && (!zone || zone === group.zone) && day(group.offset) >= window.from && day(group.offset) < window.to)
  if (path === '/admin/overview') {
    const metrics: Schema['Metric'][] = groups.length === 0 ? [] : [
      { key: 'effective_utilization', value: groups.reduce((sum, group) => sum + group.utilization, 0) / groups.length, unit: 'ratio', coverage: 0.96, baseline: 0.65 },
      { key: 'waste_seat_minutes', value: groups.reduce((sum, group) => sum + group.waste, 0), unit: 'seat_minutes', coverage: 0.96 },
      { key: 'find_seat_failure_rate', value: 0.08, unit: 'ratio', coverage: 0.92 },
    ]
    const floors = groups.flatMap((group) => group.floors).filter((floor) => floor.people >= 5)
    const minimum = Math.min(...floors.map((floor) => floor.utilization))
    if (floors.length >= 2 && minimum > 0) metrics.push({ key: 'floor_imbalance', unit: 'ratio',
      value: Math.max(...floors.map((floor) => floor.utilization)) / minimum, coverage: 0.96 })
    return json<Schema['Overview']>({ window, metric_version: 'demo-m1', metrics })
  }
  const key = path.split('/')[3]
  if (!reportKey(key)) return invalid('未知报表类型。')
  const format = search.get('format') ?? 'json'
  const groupBy = search.get('group_by') ?? 'day'
  if ((format !== 'json' && format !== 'csv') || groupBy !== 'day') return invalid('报表支持按日查看 JSON 或 CSV。')
  const column = { utilization: '利用率', waste: '浪费座位分钟', violation: '违规次数' }[key]
  const rows = groups.map((group) => ({ 日期: day(group.offset), [column]: group[key] }))
  if (format === 'json') return json<Schema['ReportResponse']>({ window, report_key: key, group_by: groupBy, rows })
  const lines = [['日期', column].join(','), ...groups.map((group) => [day(group.offset), group[key]].join(','))]
  return new Response(`\uFEFF${lines.join('\r\n')}\r\n`, { headers: {
    'Content-Type': 'text/csv; charset=utf-8', 'Content-Disposition': `attachment; filename="seatwise-${key}.csv"`,
    'X-Row-Count': String(rows.length), 'X-Generated-At': now(),
  } })
}

function policyBody(version: number, role: Schema['Role']) {
  const policy = policies.get(version)
  if (!policy) return missing()
  const { grace_period_minutes, max_booking_minutes, credit_threshold } = policy.params
  const credit_rule_deltas = Object.fromEntries(resolveRules(policy.params).map((rule) => [rule.code, rule.delta]))
  return json<Schema['Policy']>({ policy_version: version, params: role === 'STUDENT' ? undefined : policy.params,
    effective_at: policy.summary.effective_at ?? '', effective_by: policy.summary.effective_by ?? undefined,
    status: policy.summary.status, public_params: { grace_period_minutes, max_booking_minutes, credit_threshold, credit_rule_deltas } })
}

const models: Schema['ModelInfo'][] = [
  { model_version: 'demo-demand-v1', family: 'DAILY_DEMAND', status: 'ACTIVE', trained_on: { from: '2025-01-01', to: '2025-05-31' },
    metrics: { mae: 651, persistence_mae: 835, relative_gain: 0.22 }, gates: { g1: 'PASS' } },
  { model_version: 'demo-demand-7d-v1', family: 'DAILY_DEMAND_7D', status: 'ACTIVE', release_eligible: true,
    trained_on: { from: '2025-01-01', to: '2025-05-31' }, metrics: { mae: 0.30, persistence_mae: 0.52, relative_gain: 0.40 }, gates: { g1: 'PASS' } },
  { model_version: 'demo-occupancy-v1', family: 'OCCUPANCY', status: 'ACTIVE', metrics: { mae: 0.08, persistence_mae: 0.09, coverage: 0.94, calibration_gap_pp: 3.1 }, gates: { g2: 'PASS', g3: 'PASS' } },
  { model_version: 'demo-find-v1', family: 'FIND_SEAT', status: 'ACTIVE', metrics: { mae: 0.0295, persistence_mae: 0.0299, relative_gain: 0.013, calibration_gap_pp: 3.1, coverage: 0.94 }, gates: { g2: 'PASS', g3: 'PASS' } },
  { model_version: 'demo-find-v2', family: 'FIND_SEAT', status: 'CANDIDATE', metrics: { mae: 0.028, persistence_mae: 0.0299, calibration_gap_pp: 2.8, coverage: 0.95 }, gates: { g2: 'PASS', g3: 'PASS' } },
  { model_version: 'demo-find-uncalibrated', family: 'FIND_SEAT', status: 'CANDIDATE', metrics: { mae: 0.029, persistence_mae: 0.0299, calibration_gap_pp: 8.4, coverage: 0.94 }, gates: { g2: 'FAIL', g3: 'PASS' } },
]
const predictionContext: Schema['PredictionContext'] = { data_sources: ['区域聚合信号', '开放日历'],
  assumptions: '仅示范当前开放安排不变时的预测呈现，不保证有座，不代表模型真实精度。' }
function prediction(facility: Facility, slot: Slot): Schema['Prediction'] {
  const model = models.find((item) => item.family === 'FIND_SEAT' && item.status === 'ACTIVE')!
  const open = venueOpen(facility, slot)
  return { zone: { id: facility.zone.id, name: facility.zone.name }, slot, feature_as_of: new Date(Math.floor(Date.now() / 900_000) * 900_000).toISOString(), model_version: model.model_version,
    band: facility.zone.id === 'zn_north' ? 'HIGH' : 'MEDIUM', coverage: 0.94, available: open,
    probability: open && model.gates.g2 === 'PASS' ? (facility.zone.id === 'zn_north' ? 0.78 : 0.56) : null,
    proxy_metric: true, context: predictionContext, insufficient_reason: open ? null : 'NOT_READY' }
}
function longHorizonForecast(facility: Facility, search: URLSearchParams) {
  const days = Number(search.get('days') ?? 7)
  const from = search.get('from')
  if (!Number.isSafeInteger(days) || days < 1 || days > 7 || (search.get('granularity') ?? 'hour') !== 'hour' ||
    from !== null && !calendarDate(from)) return invalid('请选择 1–7 天和有效日期，粒度为 hour。')
  const demand = models.find((item) => item.family === 'DAILY_DEMAND_7D' && item.status === 'ACTIVE')
  const find = models.find((item) => item.family === 'FIND_SEAT' && item.status === 'ACTIVE')
  const envelope: Schema['LongHorizonForecast'] = { zone: { id: facility.zone.id, name: facility.zone.name },
    available: false, horizon_days: days, granularity: 'hour', proxy_metric: true,
    baseline_source: 'BOOKING_EVENTS', method: 'b3_ratio_transfer_presence_baseline',
    ...(from === null ? {} : { requested_from: from }), demand_ratios: [], series: [] }
  if (!demand || !find || demand.gates.g1 !== 'PASS' || find.gates.g2 !== 'PASS' || find.gates.g3 !== 'PASS') {
    return json<Schema['LongHorizonForecast']>({ ...envelope, insufficient_reason: 'MODEL_UNAVAILABLE' })
  }
  const anchor = day(-1)
  const target = shiftDate(anchor, 1)
  if (from !== null && from !== target) return json<Schema['LongHorizonForecast']>({ ...envelope, insufficient_reason: 'NOT_READY' })
  const ratios = [0.92, 1.04, 0.98, 1.12, 1.20, 0.84, 0.79].slice(0, days).map((p50_ratio, index) => ({
    target_date: shiftDate(target, index), p50_ratio, p90_ratio: p50_ratio + 0.18,
  }))
  const series = ratios.flatMap((demand) => Array.from({ length: 24 }, (_, hour): Schema['LongHorizonPoint'] => {
    const baseline_p50 = (facility.zone.id === 'zn_north' ? 0.20 : 0.32) + (hour >= 9 && hour < 18 ? 0.24 : 0)
    const baseline_p90 = baseline_p50 + 0.15
    const p50 = Math.min(1, baseline_p50 * demand.p50_ratio)
    const p90 = Math.min(1, baseline_p90 * demand.p90_ratio)
    const probability = Number((1 - p50 * 0.8).toFixed(4))
    return { slot_start: `${demand.target_date}T${String(hour).padStart(2, '0')}:00:00+08:00`, hour,
      p50, p90, find_seat_probability: probability, band: probability >= 0.7 ? 'HIGH' : probability >= 0.4 ? 'MEDIUM' : 'LOW',
      baseline_p50, baseline_p90, baseline_capacity: facility.capacity }
  }))
  return json<Schema['LongHorizonForecast']>({ ...envelope, available: true, anchor_date: anchor,
    anchor_mean_demand: 3200, target_start: target, feature_as_of: `${anchor}T23:59:59+08:00`, coverage: 0.94,
    model_version: demand.model_version, demand_model_version: demand.model_version, find_seat_model_version: find.model_version,
    demand_ratios: ratios, series, data_notes: ['比例分母固定为锚点前 28 天平均日需求。', '占用按小时基线与日需求比例计算。'] })
}
function predictionRead(zoneId: string, action: string, search: URLSearchParams) {
  const facility = zones.get(zoneId)
  if (!facility) return missing()
  if (action === 'long-horizon-forecast') return longHorizonForecast(facility, search)
  if (action === 'occupancy-timeline') {
    const from = search.get('from')
    const to = search.get('to')
    if (!dateTime(from) || !dateTime(to) || Date.parse(from) % 1_800_000 || Date.parse(to) % 1_800_000 ||
      Date.parse(to) <= Date.parse(from) || Date.parse(to) - Date.parse(from) > 86_400_000) return invalid('请选择有效的半小时时间范围，最长一天。')
    const model = models.find((item) => item.family === 'OCCUPANCY' && item.status === 'ACTIVE')!
    return json<Schema['OccupancyTimeline']>({ zone: { id: zoneId, name: facility.zone.name }, feature_as_of: now(), model_version: model.model_version,
      available: true, coverage: 0.94, proxy_metric: true, context: predictionContext,
      series: Array.from({ length: (Date.parse(to) - Date.parse(from)) / 1_800_000 }, (_, index) => ({
        slot_start: new Date(Date.parse(from) + index * 1_800_000).toISOString(), p50: 0.42, p90: 0.61, band: index % 2 ? 'MEDIUM' : 'HIGH', probability: null, coverage: 0.94,
      })) })
  }
  const slot = slotFrom(search.get('slot_start'), Number(search.get('duration_minutes')))
  if (!slot) return invalid('请选择半小时时段与有效预约时长。')
  if (action === 'find-seat-probability') return json(prediction(facility, slot))
  const limit = Number(search.get('limit') ?? 3)
  if (!Number.isSafeInteger(limit) || limit < 1 || limit > 3) return invalid('建议数必须为 1–3。')
  const items = [...zones.values()].filter((item) => item.zone.id !== zoneId && venueOpen(item, slot)).slice(0, limit).map((item): Schema['Alternative'] => ({
    ...prediction(item, slot), walking_minutes: 6, reason: '该区域预计更宽松；实际座位请重新查询。',
  }))
  return json<Schema['AlternativeList']>({ items })
}
function activateModel(path: string, payload: Record<string, unknown>) {
  const target = models.find((item) => encodeURIComponent(item.model_version) === path.split('/')[3])
  if (!target) return missing()
  if (!text(payload.reason)) return invalid('模型切换理由必填。')
  if (payload.confirm !== true) return problem(400, 'CONFIRMATION_REQUIRED', '模型切换需要二次确认。')
  const required = target.family === 'DAILY_DEMAND' || target.family === 'DAILY_DEMAND_7D' ? ['g1'] : ['g2', 'g3']
  if (!required.every((key) => target.gates[key] === 'PASS') || Object.values(target.gates).some((gate) => gate !== 'PASS')) return invalid('模型未通过该族全部发布闸门。')
  for (const model of models) if (model.family === target.family && model.status === 'ACTIVE') model.status = 'ROLLED_BACK'
  target.status = 'ACTIVE'
  return json<Schema['ModelActivateResponse']>({ model_version: target.model_version, status: 'ACTIVE' })
}

function read(path: string, search: URLSearchParams, me: Session) {
  const owner = me.user.id
  const [, section, part, action] = path.split('/')
  if (path === '/auth/me') return json<Schema['MeResponse']>({ role: me.role, user: { ...me.user, credit_score: score(owner) } })
  if (path === '/admin/models') return json<Schema['ModelList']>({ items: models })
  if (section === 'zones' && ['find-seat-probability', 'alternatives', 'occupancy-timeline', 'long-horizon-forecast'].includes(action)) {
    return me.role === 'STUDENT' ? predictionRead(part, action, search) : forbidden()
  }
  if (path === '/zones') {
    const date = search.get('date') ?? day()
    if (!calendarDate(date)) return invalid('日期格式无效。')
    const items = [...zones.values()].map(({ zone, seats, status, capacity }) => ({ ...zone,
      seat_available: status === 'CLOSED' ? 0 : seats.filter((seat) => seat.status === 'ACTIVE').length,
      capacity, status }))
    return json<Schema['ZoneList']>({ items })
  }
  if (section === 'zones' && action === 'layout') {
    if (!zones.has(part)) return missing()
    if (path.endsWith('/image')) {
      const state = layoutState(part)
      if (Number(search.get('version')) !== state.version) return problem(409, 'LAYOUT_CONFLICT', '平面图已更新，请重新查询。')
      return state.file ? new Response(state.file, { headers: { 'Content-Type': state.image!.media_type, 'Cache-Control': 'private, no-store' } }) : missing()
    }
    return json(layoutView(part))
  }
  if (section === 'zones' && action === 'seats') {
    const facility = zones.get(part)
    if (!facility) return missing()
    const slot = slotFrom(search.get('slot_start'), Number(search.get('duration_minutes') ?? 0))
    if (!slot) return invalid('请选择半小时时段及 30 分钟倍数的时长。')
    const { zone, seats } = facility
    const open = venueOpen(facility, slot)
    return json<Schema['SeatMap']>({ zone: { id: zone.id, name: zone.name }, slot, quota: 1, seats: seats.map((seat) => seatView(seat, open, slot)) })
  }
  if (path === '/admin/users') {
    const page = Number(search.get('page') ?? 0)
    const size = Number(search.get('size') ?? 20)
    if (!Number.isInteger(page) || page < 0 || !Number.isInteger(size) || size < 1 || size > 100) return invalid('分页参数无效。')
    return listPage([...accounts.keys()].sort().map(managedUser), search)
  }
  if (path === '/bookings') return listPage([...bookings.values()].filter((item) => item.owner === owner).map(({ value }) => bookingView(value)).reverse(), search)
  if (section === 'bookings' && part && !action) {
    const item = bookings.get(part)
    return !item ? missing() : item.owner !== owner ? forbidden() : json(bookingView(item.value))
  }
  if (path === '/credit/account') {
    const value = score(owner)
    const tiers = activePolicy().params.credit_priority_tiers ?? []
    const eligible = tiers.filter((tier) => value >= tier.min_score).sort((first, second) => second.min_score - first.min_score)[0]
    const next = tiers.filter((tier) => value < tier.min_score).sort((first, second) => first.min_score - second.min_score)[0]
    return json<Schema['CreditAccount']>({ score: value, tier: eligible ? `DEMO_${eligible.min_score}` : 'NORMAL',
      window_days: 180, next_tier_score: next?.min_score ?? null, updated_at: now() })
  }
  if (path === '/credit/ledger') return listPage([...ledger.values()].filter((item) => item.owner === owner)
    .map(({ value }) => ({ ...value, appealable: canAppeal(value) })).reverse(), search)
  if (path === '/credit/rules') return json<Schema['CreditRuleList']>({ items: resolveRules(activePolicy().params) })
  if (path === '/appeals' || path === '/admin/appeals') {
    const status = search.get('status')
    const items = [...appeals.values()].filter((item) => (path === '/admin/appeals' || item.owner === owner) && (!status || status === item.value.status))
    return listPage(items.map(({ value }) => value).reverse(), search)
  }
  if (section === 'appeals' && part && !action) {
    const item = appeals.get(part)
    return !item ? missing() : item.owner !== owner && me.role !== 'ADMIN' ? forbidden() : json<Schema['Appeal']>({ ...item.value, evidence: item.evidence })
  }
  if (path === '/policies/current') return policyBody(activeVersion, me.role)
  if (section === 'policies') {
    if (me.role === 'STUDENT') return forbidden()
    return part ? policyBody(Number(part), me.role) : listPage([...policies.values()].map(({ summary }) => summary).reverse(), search)
  }
  const maintenance = /^\/admin\/zones\/([^/]+)\/seats$/.exec(path)
  if (maintenance) {
    const facility = zones.get(maintenance[1])
    return facility ? json<{ items: ManagedSeat[] }>({ items: facility.seats }) : missing()
  }
  if (path === '/admin/overview' || /^\/admin\/reports\/[^/]+$/.test(path)) return aggregates(path, search)
  return missing()
}

export async function mockFetch(url: string, init: RequestInit = {}): Promise<Response> {
  init.signal?.throwIfAborted()
  // Restore once on first use, never resurrect a token revoked by demo logout.
  if (canRestoreSession && sessions.size === 0) {
    canRestoreSession = false
    const restored = readSession()
    if (restored && Date.parse(restored.expires_at) > Date.now() && restored.access_token.startsWith('demo-token_') && accounts.get(restored.user.id)?.role === restored.role && accounts.get(restored.user.id)?.enabled !== false) {
      sessions.set(restored.access_token, restored)
    }
  }
  const { pathname, searchParams } = new URL(url, 'https://seatwise.local')
  if (!pathname.startsWith(`${base}/`)) return missing()
  const path = pathname.slice(base.length)
  const method = init.method ?? 'GET'
  const headers = new Headers(init.headers)
  const multipart = init.body instanceof FormData ? init.body : undefined
  let raw = init.body == null || multipart ? '' : String(init.body)
  let payload: unknown = {}
  if (raw) {
    try { payload = JSON.parse(raw) } catch { return invalid('请求体不是有效 JSON。') }
  }
  if (!record(payload)) return invalid('请求体必须为 JSON 对象。')
  if (path.startsWith('/device/')) return deviceMock(path, method, headers, payload)
  if (method === 'POST' && path === '/auth/login') {
    const username = payload.username
    if (!text(username) || !text(payload.password)) return invalid('请输入账号和密码。')
    const normalized = username.trim().toLowerCase()
    const account = accounts.get(normalized)
    if (!account || account.enabled === false || payload.password !== (account.password ?? 'demo')) return problem(401, 'UNAUTHENTICATED', '账号或密码不正确。')
    const session: Session = { access_token: id('demo-token'), expires_at: new Date(Date.now() + 8 * 3_600_000).toISOString(), role: account.role,
      user: { id: normalized, display_name: account.name, credit_score: score(normalized) } }
    sessions.set(session.access_token, session)
    return json(session)
  }
  const token = headers.get('Authorization')?.match(/^Bearer (\S+)$/)?.[1]
  const session = token && sessions.get(token)
  if (!session || Date.parse(session.expires_at) <= Date.now() || accounts.get(session.user.id)?.enabled === false) return problem(401, 'UNAUTHENTICATED', '请先登录，或重新登录已过期的账号。')
  if (method === 'POST' && path === '/auth/logout') {
    sessions.delete(session.access_token)
    return new Response(null, { status: 204 })
  }
  const isModel = method === 'POST' && /^\/admin\/models\/[^/]+\/activate$/.test(path)
  const modelList = method === 'GET' && path === '/admin/models'
  if (modelList && session.role !== 'ADMIN' && session.role !== 'OPERATOR') return forbidden()
  if (isModel && session.role !== 'OPERATOR') return forbidden()
  if (path.startsWith('/admin/') && !modelList && !isModel && session.role !== 'ADMIN') return forbidden()
  if (session.role === 'OPERATOR' && !modelList && !isModel && path !== '/auth/me' && !path.startsWith('/policies')) return forbidden()
  if (method === 'GET') return read(path, searchParams, session)
  const layoutZone = method === 'POST' ? /^\/admin\/zones\/([^/]+)\/layout$/.exec(path)?.[1] : undefined
  if (layoutZone) {
    const key = headers.get('Idempotency-Key')
    if (!key || !uuid7.test(key) || !multipart) return invalid('布局保存需要 UUID v7 幂等键与 multipart 请求。')
    return layoutWrite(layoutZone, multipart, session, key)
  }
  const isBooking = method === 'POST' && /^\/bookings(?:\/[^/]+\/(check-in|release|away|return|cancel))?$/.test(path)
  const isPolicy = method === 'POST' && /^\/policies(?:\/\d+\/activate)?$/.test(path)
  const isAppeal = method === 'POST' && (path === '/appeals' || /^\/admin\/appeals\/[^/]+\/decision$/.test(path))
  const isFacility = (method === 'POST' && (path === '/admin/zones' || /^\/admin\/zones\/[^/]+\/closures$/.test(path))) ||
    (method === 'PATCH' && /^\/admin\/(zones|seats)\/[^/]+$/.test(path))
  const importZone = method === 'POST' ? /^\/admin\/zones\/([^/]+)\/seats\/import$/.exec(path)?.[1] : undefined
  const isUser = (method === 'POST' && path === '/admin/users') || (method === 'PATCH' && /^\/admin\/users\/[^/]+$/.test(path))
  if (!isBooking && !isPolicy && !isAppeal && !isFacility && !importZone && !isModel && !isUser) return missing()
  if (importZone) {
    const file = multipart?.get('file')
    if (!(file instanceof File) || !file.size) return invalid('请选择非空 CSV 文件。')
    raw = await readCsv(file)
    init.signal?.throwIfAborted()
    if (!raw) return invalid('无法读取 CSV 文件。')
  } else if (multipart) return invalid('请求体必须为 JSON 对象。')
  if ((isPolicy && session.role !== 'ADMIN') || ((isBooking || path === '/appeals') && session.role !== 'STUDENT')) return forbidden()
  const idempotency = headers.get('Idempotency-Key')
  if (((isBooking || isModel || isUser || (isPolicy && path.endsWith('/activate'))) && !idempotency) || (idempotency && !uuid7.test(idempotency))) return invalid('Idempotency-Key 必须为 UUID v7。')
  const owner = session.user.id
  const key = idempotency ?? ''
  const intent = isUser ? path === '/admin/users'
    ? [typeof payload.username === 'string' ? payload.username.trim().toLowerCase() : payload.username,
      typeof payload.display_name === 'string' ? payload.display_name.trim() : payload.display_name, payload.password]
    : [payload.enabled, typeof payload.reason === 'string' ? payload.reason.trim() : payload.reason]
    : isBooking ? path === '/bookings'
    ? [payload.seat_id, slotFrom(payload.slot_start, payload.duration_minutes)?.start, payload.duration_minutes]
    : path.endsWith('/check-in') ? [payload.seat_code ?? null, payload.qr_token ?? null] : []
    : isModel ? [payload.confirm, typeof payload.reason === 'string' ? payload.reason.trim() : payload.reason]
    : isPolicy && path.endsWith('/activate') ? [payload.confirm, payload.reason] : raw
  const fingerprint = JSON.stringify([method, path, intent])
  const prior = key && replay.get(key)
  if (prior) {
    if (prior.owner !== owner) return forbidden()
    if (prior.fingerprint !== fingerprint) return invalid('相同幂等键不能用于不同内容。')
    const headers = new Headers(prior.response.headers)
    headers.set('Idempotent-Replay', 'true')
    return new Response(prior.response.clone().body, { status: prior.response.status, headers })
  }
  const response = isUser ? userWrite(owner, path, payload) : isModel ? activateModel(path, payload) : isBooking ? bookingWrite(owner, path, payload) : isPolicy ? policyWrite(owner, path, payload)
    : isAppeal ? appealWrite(owner, path, payload) : importZone ? importSeats(importZone, raw) : facilityWrite(path, payload)
  if (key && response.ok) replay.set(key, { owner, fingerprint, response: response.clone() })
  return response
}
