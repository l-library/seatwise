import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, test } from 'vitest'
import { ApiError } from '../api/client'
import type { components } from '../api/schema'
import { clearSession, writeSession, type Role } from '../auth/session'
import RequestError from './RequestError'

const error = new ApiError({ status: 409, title: '预约状态已变化', code: 'BOOKING_STATE_CONFLICT',
  detail: '尚未到预约开始时间，请于开始后在宽限期内签到。', trace_id: 'trace-secret',
  problem: { type: 'about:blank', title: '预约状态已变化', status: 409, code: 'BOOKING_STATE_CONFLICT',
    detail: '尚未到预约开始时间，请于开始后在宽限期内签到。', trace_id: 'trace-secret', current_state: 'PENDING_CHECKIN',
    errors: [{ field: 'seat_code', message: '请核对现场座位码。' }],
    violations: [{ code: 'CREDIT_TOO_LOW', message: '信用分不足，暂不能预约。' }] },
})

afterEach(() => { cleanup(); clearSession() })

test.each([undefined, 'STUDENT', 'ADMIN', 'OPERATOR'] as const)('错误原因直接可见，技术信息按角色展示：%s', (role?: Role) => {
  if (role) writeSession({ role, access_token: 'token', expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: 'user', display_name: '用户', credit_score: 100 } })
  render(<MemoryRouter><RequestError error={error} /></MemoryRouter>)
  if (role === 'ADMIN' || role === 'OPERATOR') expect(screen.getByText(error.detail!)).toBeTruthy()
  else {
    expect(screen.getByText('预约状态已变化，请核对当前状态后再操作。')).toBeTruthy()
    expect(screen.queryByText(error.detail!)).toBeNull()
  }
  if (role === 'ADMIN' || role === 'OPERATOR') {
    expect(screen.getByText('seat_code：请核对现场座位码。')).toBeTruthy()
    expect(screen.getByText('信用分不足，暂不能预约。')).toBeTruthy()
  } else {
    expect(screen.queryByText(/请核对现场座位码|信用分不足/)).toBeNull()
    expect(screen.queryByText(/seat_code/)).toBeNull()
  }
  expect(screen.queryByText(/CREDIT_TOO_LOW/)).toBeNull()
  if (role === 'OPERATOR') {
    const summary = screen.getByText('技术信息')
    expect(summary.closest('details')?.open).toBe(false)
    fireEvent.click(summary)
    expect(screen.getByText('HTTP 409').closest('details')?.open).toBe(true)
    expect(screen.getByText('错误码：BOOKING_STATE_CONFLICT')).toBeTruthy()
    expect(screen.getByText('追踪编号：trace-secret')).toBeTruthy()
  } else {
    expect(screen.queryByText('技术信息')).toBeNull()
    expect(screen.queryByText(/HTTP|PENDING_CHECKIN|BOOKING_STATE_CONFLICT/)).toBeNull()
    if (role === 'ADMIN') expect(screen.getByText('错误编号：trace-secret（如需排查可发给运维）')).toBeTruthy()
    else expect(screen.queryByText(/trace-secret/)).toBeNull()
  }
})

test('技术信息中的申诉编号使用短号，无法解析时使用中文兜底且不泄露内部 ID', () => {
  writeSession({ role: 'OPERATOR', access_token: 'token', expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: 'operator', display_name: '运维', credit_score: 100 } })
  const makeError = (appealId: string) => new ApiError({ status: 409, title: '重复申诉', code: 'APPEAL_ALREADY_OPEN',
    detail: '该扣分记录已有待处理申诉。', trace_id: 'trace-appeal',
    problem: { type: 'about:blank', title: '重复申诉', status: 409, code: 'APPEAL_ALREADY_OPEN',
      detail: '该扣分记录已有待处理申诉。', trace_id: 'trace-appeal', appeal_id: appealId } })
  const view = render(<MemoryRouter><RequestError error={makeError('ap_7')} /></MemoryRouter>)
  fireEvent.click(screen.getByText('技术信息'))
  expect(screen.getByText('已有申诉：申诉 #7')).toBeTruthy()
  expect(view.container.textContent).not.toContain('ap_7')

  view.rerender(<MemoryRouter><RequestError error={makeError('ap_custom')} /></MemoryRouter>)
  expect(screen.getByText('已有申诉：申诉记录')).toBeTruthy()
  expect(view.container.textContent).not.toContain('ap_custom')
})

test.each([
  ['SEAT_TAKEN', 409, '该座位已被占用，请选择备选座位或重新选座。'],
  ['SEAT_CODE_INVALID', 409, '座位码不正确，请核对现场座位码后重新输入。'],
  ['QR_TOKEN_EXPIRED', 409, '二维码已过期，请扫描设备刷新后的二维码。'],
  ['QR_TOKEN_INVALID', 409, '二维码无效，请重新扫描设备上的二维码。'],
  ['QR_TOKEN_ZONE_MISMATCH', 409, '该二维码不属于当前预约区域，请前往对应区域扫码。'],
  ['CHECK_IN_TOO_EARLY', 409, '还没到签到时间，请在预约开始时再签到。'],
  ['RATE_LIMITED', 429, '操作太频繁，请稍后重试。'],
  ['SERVICE_UNAVAILABLE', 503, '服务暂时不可用，请稍后重试。'],
] as const)('学生按错误码看到中文，不显示服务端英文原因：%s', (code, status, text) => {
  writeSession({ role: 'STUDENT', access_token: 'token', expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: 'user', display_name: '用户', credit_score: 100 } })
  render(<MemoryRouter><RequestError error={new ApiError({ status, title: code, code, detail: 'The seat was taken by another user.' })} /></MemoryRouter>)
  expect(screen.getByText(text)).toBeTruthy()
  expect(screen.queryByText(/seat was taken|The seat/i)).toBeNull()
})

test('学生遇到未知错误码时使用通用中文兜底，不泄露英文 detail 或工程标题', () => {
  writeSession({ role: 'STUDENT', access_token: 'token', expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: 'user', display_name: '用户', credit_score: 100 } })
  render(<MemoryRouter><RequestError error={new ApiError({ status: 409, title: 'CONFLICT', detail: 'Unexpected conflict from upstream.' })} /></MemoryRouter>)
  expect(screen.getByText('请求未完成。请核对当前状态和规则后再操作。')).toBeTruthy()
  expect(screen.queryByText(/Unexpected conflict|CONFLICT/)).toBeNull()
})

test('无服务端原因时仍提供可执行的重试建议', () => {
  render(<MemoryRouter><RequestError error={new Error('Network error')} /></MemoryRouter>)
  expect(screen.getByText('请求未完成，请重试。')).toBeTruthy()
  expect(screen.queryByText('Network error')).toBeNull()
})


test.each(['ADMIN', 'OPERATOR'] as const)('业务校验错误给出具体操作，网络诊断不进入正文：%s', (role) => {
  writeSession({ role, access_token: 'token', expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: 'staff', display_name: '用户', credit_score: 100 } })
  const view = render(<MemoryRouter><RequestError error={new Error('模拟结果不完整，请重新计算。')} /></MemoryRouter>)
  expect(screen.getByText('模拟结果不完整，请重新计算。')).toBeTruthy()
  view.rerender(<MemoryRouter><RequestError error={new TypeError('Failed to fetch')} /></MemoryRouter>)
  expect(screen.getByText('请求未完成。请稍后重试。')).toBeTruthy()
  expect(screen.getByRole('alert').querySelector('p')?.textContent).not.toContain('Failed to fetch')
})

test('429 无可用原因时不暴露 HTTP 诊断，保留手动重试', () => {
  let retries = 0
  render(<MemoryRouter><RequestError error={new ApiError({ status: 429, title: 'HTTP 429' })} retry={() => { retries++ }} /></MemoryRouter>)
  expect(screen.getByText('操作太频繁，请稍后重试。')).toBeTruthy()
  expect(screen.queryByText(/HTTP|429/)).toBeNull()
  fireEvent.click(screen.getByRole('button', { name: '重试' }))
  expect(retries).toBe(1)
})

test.each([undefined, 'STUDENT', 'ADMIN', 'OPERATOR'] as const)('历史首次结果不可恢复时保留原因、明确先核对且不提供重试：%s', (role?: Role) => {
  if (role) writeSession({ role, access_token: 'token', expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: 'user', display_name: '用户', credit_score: 100 } })
  let retries = 0
  render(<MemoryRouter><RequestError error={new ApiError({ status: 409, title: '原操作结果不可恢复', code: 'IDEMPOTENCY_RESULT_UNAVAILABLE', detail: '历史首次结果无法恢复。', trace_id: 'legacy-secret' })} retry={() => { retries++ }} /></MemoryRouter>)
  if (role === 'ADMIN' || role === 'OPERATOR') expect(screen.getByText('历史首次结果无法恢复。')).toBeTruthy()
  else expect(screen.getByText('暂时无法确认原操作结果。')).toBeTruthy()
  expect(screen.getByText('请查看对应记录确认操作结果，或联系管理员协助查询。')).toBeTruthy()
  expect(screen.queryByRole('button', { name: '重试' })).toBeNull()
  expect(screen.queryByText(/后重试|后再操作/)).toBeNull()
  expect(retries).toBe(0)
  if (!role || role === 'STUDENT') expect(screen.queryByText(/HTTP|IDEMPOTENCY_RESULT_UNAVAILABLE|legacy-secret/)).toBeNull()
  if (role === 'OPERATOR') {
    expect(screen.getByText('HTTP 409').closest('details')?.open).toBe(false)
    expect(screen.getByText('错误码：IDEMPOTENCY_RESULT_UNAVAILABLE')).toBeTruthy()
  }
})

test('历史结果不可恢复且没有 detail 时不泄露工程标题或建议重复提交', () => {
  render(<MemoryRouter><RequestError error={new ApiError({ status: 409, title: 'IDEMPOTENCY_RESULT_UNAVAILABLE', code: 'IDEMPOTENCY_RESULT_UNAVAILABLE' })} /></MemoryRouter>)
  expect(screen.getByText('暂时无法确认原操作结果。')).toBeTruthy()
  expect(screen.getByText('请查看对应记录确认操作结果，或联系管理员协助查询。')).toBeTruthy()
  expect(screen.queryByText(/IDEMPOTENCY_RESULT_UNAVAILABLE|重试|后再操作/)).toBeNull()
})

test('错误组件从空状态到错误后仍订阅身份变化，不保留旧角色的技术信息', () => {
  const view = render(<MemoryRouter><RequestError error={undefined} /></MemoryRouter>)
  view.rerender(<MemoryRouter><RequestError error={error} /></MemoryRouter>)
  act(() => writeSession({ role: 'ADMIN', access_token: 'token', expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: 'admin', display_name: '管理员', credit_score: 100 } }))
  expect(screen.queryByText('技术信息')).toBeNull()
  expect(screen.getByText('错误编号：trace-secret（如需排查可发给运维）')).toBeTruthy()
  expect(screen.getByText('seat_code：请核对现场座位码。')).toBeTruthy()
  act(() => clearSession())
  expect(screen.queryByText('技术信息')).toBeNull()
  expect(screen.queryByText(/seat_code|trace-secret/)).toBeNull()
})

test.each(['/login', '/student/bookings'])('401 仅在登录页以外显示重新登录链接：%s', (path) => {
  render(<MemoryRouter initialEntries={[path]}><RequestError error={new ApiError({ status: 401, title: '登录失败', detail: '请检查账号和密码。' })} /></MemoryRouter>)
  expect(Boolean(screen.queryByRole('link', { name: '重新登录' }))).toBe(path !== '/login')
})

type ViolationCode = components['schemas']['Violation']['code']

function ruleViolation(codes: Array<[ViolationCode, string]>, detail = 'Requested slot is outside the zone opening hours') {
  return new ApiError({ status: 409, title: 'RULE_VIOLATION', code: 'RULE_VIOLATION', detail,
    problem: { type: 'about:blank', title: 'RULE_VIOLATION', status: 409, code: 'RULE_VIOLATION', detail, trace_id: 'trace-rule',
      violations: codes.map(([code, message]) => ({ code, message })) } })
}

function student() {
  writeSession({ role: 'STUDENT', access_token: 'token', expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: 'user', display_name: '用户', credit_score: 100 } })
}

test('学生遇到 ZONE_CLOSED 只看到一行中文，不渲染服务端英文 violation 原文', () => {
  student()
  render(<MemoryRouter><RequestError error={ruleViolation([['ZONE_CLOSED', 'Zone closed for this slot.']])} /></MemoryRouter>)
  const alert = screen.getByRole('alert')
  expect(alert.textContent).toBe('所选时间不在区域开放时间内，请换时段或区域。')
  expect(alert.querySelectorAll('p')).toHaveLength(1)
  expect(alert.textContent).not.toMatch(/[A-Za-z]{3,}/)
  expect(screen.queryByText(/该操作不符合当前预约规则/)).toBeNull()
})

test('学生 VALIDATION_FAILED 不渲染 errors[].message 原文', () => {
  student()
  render(<MemoryRouter><RequestError error={new ApiError({ status: 400, title: 'VALIDATION_FAILED', code: 'VALIDATION_FAILED',
    detail: 'duration_minutes must be a multiple of 30',
    problem: { type: 'about:blank', title: 'VALIDATION_FAILED', status: 400, code: 'VALIDATION_FAILED',
      detail: 'duration_minutes must be a multiple of 30', trace_id: 'trace-validation',
      errors: [{ field: 'duration_minutes', message: 'must be a multiple of 30' }] } })} /></MemoryRouter>)
  expect(screen.getByText('提交的信息不完整或格式不正确，请核对后重试。')).toBeTruthy()
  expect(screen.queryByText(/must be a multiple|duration_minutes/)).toBeNull()
})

test('学生遇到未知 violation code 退回通用中文，不泄露英文原文', () => {
  student()
  render(<MemoryRouter><RequestError error={ruleViolation([['OUT_OF_ORDER' as unknown as ViolationCode, 'Unknown violation from upstream.']])} /></MemoryRouter>)
  expect(screen.getByText('该操作不符合当前预约规则，请核对后重试。')).toBeTruthy()
  expect(screen.queryByText(/Unknown violation|OUT_OF_ORDER/)).toBeNull()
})

test('学生多个 violation 按顺序去重展示，仍不出现原文', () => {
  student()
  render(<MemoryRouter><RequestError error={ruleViolation([
    ['QUOTA_FULL', 'Quota full.'],
    ['SEAT_NOT_AVAILABLE', 'Seat not available.'],
    ['QUOTA_FULL', 'Quota full again.'],
  ])} /></MemoryRouter>)
  expect(screen.getByRole('alert').textContent).toBe('该时段名额已满，请选择其他时段或加入候补。该座位当前不可预约，请选择其他座位。')
  expect(screen.queryByText(/Quota|Seat not available/)).toBeNull()
})

test('ADMIN 对同样的 violation 载荷仍看到原文', () => {
  writeSession({ role: 'ADMIN', access_token: 'token', expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: 'admin', display_name: '管理员', credit_score: 100 } })
  render(<MemoryRouter><RequestError error={ruleViolation([['ZONE_CLOSED', 'Zone closed for this slot.']])} /></MemoryRouter>)
  expect(screen.getByText('Requested slot is outside the zone opening hours')).toBeTruthy()
  expect(screen.getByText('Zone closed for this slot.')).toBeTruthy()
})

test('受保护页面 401 UNAUTHENTICATED 提示登录状态失效，不误报密码错误', () => {
  student()
  render(<MemoryRouter initialEntries={['/student/bookings']}><RequestError error={new ApiError({ status: 401, title: 'UNAUTHENTICATED', code: 'UNAUTHENTICATED', detail: '缺少访问令牌' })} /></MemoryRouter>)
  expect(screen.getByText('登录状态已失效，请重新登录。')).toBeTruthy()
  expect(screen.queryByText(/密码|缺少访问令牌/)).toBeNull()
  expect(screen.getByRole('link', { name: '重新登录' })).toBeTruthy()
})

test('登录页 401 UNAUTHENTICATED 仍提示账号或密码不正确', () => {
  student()
  render(<MemoryRouter initialEntries={['/login']}><RequestError error={new ApiError({ status: 401, title: 'UNAUTHENTICATED', code: 'UNAUTHENTICATED', detail: '令牌格式无效' })} /></MemoryRouter>)
  expect(screen.getByText('账号或密码不正确，请重新输入。')).toBeTruthy()
  expect(screen.queryByText(/令牌格式无效/)).toBeNull()
  expect(screen.queryByRole('link', { name: '重新登录' })).toBeNull()
})

test('带尾斜杠的 /login/ 仍按登录页处理，显示密码提示而不是失效提示', () => {
  student()
  render(<MemoryRouter initialEntries={['/login/']}><RequestError error={new ApiError({ status: 401, title: 'UNAUTHENTICATED', code: 'UNAUTHENTICATED', detail: '缺少访问令牌' })} /></MemoryRouter>)
  expect(screen.getByText('账号或密码不正确，请重新输入。')).toBeTruthy()
  expect(screen.queryByText(/登录状态已失效|缺少访问令牌/)).toBeNull()
  expect(screen.queryByRole('link', { name: '重新登录' })).toBeNull()
})
