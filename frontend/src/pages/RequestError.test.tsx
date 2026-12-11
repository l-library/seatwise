import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, test } from 'vitest'
import { ApiError } from '../api/client'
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
  expect(screen.getByText(error.detail!)).toBeTruthy()
  expect(screen.getByText(role === 'ADMIN' || role === 'OPERATOR' ? 'seat_code：请核对现场座位码。' : '请核对现场座位码。')).toBeTruthy()
  expect(screen.getByText('信用分不足，暂不能预约。')).toBeTruthy()
  expect(screen.queryByText(/CREDIT_TOO_LOW/)).toBeNull()
  if (!role || role === 'STUDENT') expect(screen.queryByText(/seat_code/)).toBeNull()
  if (role === 'OPERATOR') {
    const summary = screen.getByText('技术信息')
    expect(summary.closest('details')?.open).toBe(false)
    fireEvent.click(summary)
    expect(screen.getByText('HTTP 409 · BOOKING_STATE_CONFLICT').closest('details')?.open).toBe(true)
    expect(screen.getByText('追踪编号：trace-secret')).toBeTruthy()
  } else {
    expect(screen.queryByText('技术信息')).toBeNull()
    expect(screen.queryByText(/HTTP|PENDING_CHECKIN|BOOKING_STATE_CONFLICT/)).toBeNull()
    if (role === 'ADMIN') expect(screen.getByText('错误编号：trace-secret（如需排查可发给运维）')).toBeTruthy()
    else expect(screen.queryByText(/trace-secret/)).toBeNull()
  }
})

test('无服务端原因时仍提供可执行的重试建议', () => {
  render(<MemoryRouter><RequestError error={new Error('Network error')} /></MemoryRouter>)
  expect(screen.getByText('请求未完成。请检查服务连接后重试。')).toBeTruthy()
  expect(screen.queryByText('Network error')).toBeNull()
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
