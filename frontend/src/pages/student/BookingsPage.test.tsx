import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import type { components } from '../../api/schema'
import { clearSession, writeSession } from '../../auth/session'
import BookingsPage from './BookingsPage'

const booking: components['schemas']['Booking'] = {
  id: 'future-booking', zone: { id: 'east', name: '东区' }, seat: { id: 'e1', label: 'E-01' },
  slot: { start: '2030-03-28T10:00:00+08:00', end: '2030-03-28T11:00:00+08:00' },
  state: 'PENDING_CHECKIN', policy_version: 12, created_at: '2030-03-28T09:50:00+08:00', check_in_deadline: '2030-03-28T10:15:00+08:00',
  actions: { can_check_in: true, can_away: false, can_release: false, can_cancel: true },
}

function session() {
  writeSession({ access_token: 'booking-test', role: 'STUDENT', expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: 'student', display_name: '学生', credit_score: 100 } })
}

afterEach(() => { cleanup(); clearSession(); vi.useRealTimers(); vi.unstubAllEnvs() })

test('未来签到不能提交，到时自动开放；服务端错误紧邻签到表单', async () => {
  vi.useFakeTimers()
  vi.setSystemTime(new Date('2030-03-28T09:59:59+08:00'))
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  session()
  const fetcher = vi.fn(async (_url: string, init: RequestInit) => init.method === 'POST'
    ? Response.json({ type: 'about:blank', title: '签到失败', status: 409, code: 'SEAT_CODE_INVALID', detail: '座位码不正确，请核对后重试。', trace_id: 'check-in-test' }, { status: 409, headers: { 'Content-Type': 'application/problem+json' } })
    : Response.json({ items: [booking], page: 0, size: 20, total: 1 }))
  vi.stubGlobal('fetch', fetcher)
  await act(async () => { render(<MemoryRouter><BookingsPage /></MemoryRouter>) })
  const input = screen.getByRole<HTMLInputElement>('textbox', { name: '现场座位码' })
  const submit = screen.getByRole<HTMLButtonElement>('button', { name: '签到' })
  expect(screen.getByText('将于 10:00 开放签到')).toBeTruthy()
  expect(input.disabled).toBe(true)
  expect(submit.disabled).toBe(true)
  fireEvent.submit(input.closest('form')!)
  expect(fetcher.mock.calls.filter(([, init]) => init.method === 'POST')).toHaveLength(0)
  await act(() => vi.advanceTimersByTimeAsync(1_000))
  expect(submit.disabled).toBe(false)
  expect(input.disabled).toBe(false)
  expect(screen.queryByText('将于 10:00 开放签到')).toBeNull()
  fireEvent.change(input, { target: { value: 'wrong-code' } })
  await act(async () => { fireEvent.click(submit) })
  expect(screen.getByRole('alert').closest('form')).toBe(input.closest('form'))
  expect(screen.getByText('座位码不正确，请核对现场座位码后重新输入。')).toBeTruthy()
  expect(fetcher.mock.calls.filter(([, init]) => init.method === 'POST')).toHaveLength(1)
})

test('客户端时钟不会覆盖服务端禁止签到的动作权限', async () => {
  vi.setSystemTime(new Date('2030-03-28T10:00:00+08:00'))
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  session()
  vi.stubGlobal('fetch', async () => Response.json({ items: [{ ...booking, actions: { ...booking.actions, can_check_in: false } }], page: 0, size: 20, total: 1 }))
  render(<MemoryRouter><BookingsPage /></MemoryRouter>)
  await screen.findByRole('heading', { name: '东区 · E-01' })
  expect(screen.queryByRole('button', { name: '签到' })).toBeNull()
  expect(screen.queryByRole('textbox', { name: '现场座位码' })).toBeNull()
})

test('仅强制释放展示管理员理由，普通释放不显示空标签', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  session()
  const released = { can_check_in: false, can_away: false, can_release: false, can_cancel: false }
  const forced: components['schemas']['Booking'] = { ...booking, id: 'forced', seat: { id: 'e1', label: 'E-01' }, state: 'FINISHED',
    settle_reason: 'FORCED_RELEASE', release_reason: '区域临时检修，座位暂停使用', actions: released }
  const cancelled: components['schemas']['Booking'] = { ...booking, id: 'cancelled', seat: { id: 'e2', label: 'E-02' }, state: 'CANCELLED',
    settle_reason: 'USER_CANCEL', release_reason: null, actions: released }
  vi.stubGlobal('fetch', async () => Response.json({ items: [forced, cancelled], page: 0, size: 20, total: 2 }))
  render(<MemoryRouter><BookingsPage /></MemoryRouter>)
  const reason = await screen.findByText('管理员强制释放：区域临时检修，座位暂停使用')
  expect(screen.getAllByText(/管理员强制释放：/)).toHaveLength(1)
  expect(reason.closest('article')?.textContent).toContain('E-01')
  const cancelledCard = screen.getByRole('heading', { name: '东区 · E-02' }).closest('article')!
  expect(within(cancelledCard).queryByText(/管理员强制释放/)).toBeNull()
  expect(within(cancelledCard).queryByText('查看释放来源')).toBeTruthy()
})
