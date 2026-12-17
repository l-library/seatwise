import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react'
import { MemoryRouter, Route, Routes, useLocation } from 'react-router'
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
  await screen.findByRole('heading', { name: '东区 E-01' })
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
  const cancelledCard = screen.getByRole('heading', { name: '东区 E-02' }).closest('article')!
  expect(within(cancelledCard).queryByText(/管理员强制释放/)).toBeNull()
  expect(within(cancelledCard).queryByText('查看结束原因')).toBeTruthy()
})

test('没有计分记录时展示本次计分区域且不显示内部编码', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  session()
  vi.stubGlobal('fetch', async () => Response.json({ items: [{ ...booking, id: 'no-credit', credit_entries: [] }], page: 0, size: 20, total: 1 }))
  render(<MemoryRouter><BookingsPage /></MemoryRouter>)
  const card = (await screen.findByRole('heading', { name: '东区 E-01' })).closest('article')!
  expect(within(card).getByRole('region', { name: '本次计分' })).toBeTruthy()
  expect(within(card).getByText('本次计分：无加减分')).toBeTruthy()
  expect(card.textContent).not.toMatch(/NO_SHOW|CHECK_OUT|R_NO_SHOW|policy_version|PENDING_CHECKIN/)
})

test('本次计分展示奖惩、冲正与申诉状态，已有申诉不再提供重复入口', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  session()
  const scored: components['schemas']['Booking'] = {
    ...booking, id: 'scored-booking', state: 'FINISHED', settle_reason: 'NO_SHOW',
    actions: { can_check_in: false, can_away: false, can_release: false, can_cancel: false },
    credit_entries: [
      { id: 'cle_penalty', occurred_at: '2030-03-28T10:16:00+08:00', reason_code: 'NO_SHOW', delta: -5,
        description: '超过宽限期未签到', reversed: false, appealable: true },
      { id: 'cle_reward', occurred_at: '2030-03-28T11:00:00+08:00', reason_code: 'CHECK_OUT', delta: 1,
        description: '主动离座释放', reversed: false, appealable: false },
      { id: 'cle_fixed', occurred_at: '2030-03-28T11:05:00+08:00', reason_code: 'NO_SHOW', delta: -5,
        description: '超过宽限期未签到', reversed: true, appealable: false, appeal_status: 'REVERSED' },
      { id: 'cle_pending', occurred_at: '2030-03-28T11:10:00+08:00', reason_code: 'AWAY_TIMEOUT', delta: -2,
        description: '暂离超时未返回', reversed: false, appealable: true, appeal_status: 'OPEN' },
      { id: 'cle_rejected', occurred_at: '2030-03-28T11:15:00+08:00', reason_code: 'NO_SHOW', delta: -5,
        description: '超过宽限期未签到', reversed: false, appealable: true, appeal_status: 'REJECTED' },
    ],
  }
  vi.stubGlobal('fetch', async () => Response.json({ items: [scored], page: 0, size: 20, total: 1 }))
  render(<MemoryRouter><BookingsPage /></MemoryRouter>)
  const card = (await screen.findByRole('heading', { name: '东区 E-01' })).closest('article')!
  expect(within(card).getAllByText('本次计分：未按时签到 -5 分')).toHaveLength(2)
  expect(within(card).getByText('本次计分：按时主动离座 +1 分')).toBeTruthy()
  expect(within(card).getByText('已纠正，退回 5 分')).toBeTruthy()
  expect(within(card).getByText('本次计分：暂离超时未归 -2 分')).toBeTruthy()
  expect(within(card).getByText('该扣分正在申诉')).toBeTruthy()
  expect(within(card).getByText('申诉未通过')).toBeTruthy()
  const appealLinks = within(card).getAllByRole('link', { name: '对此记录申诉' })
  expect(appealLinks).toHaveLength(1)
  expect(appealLinks[0].getAttribute('href')).toBe('/student/credit?entry=cle_penalty&appeal=1#credit-ledger')
  expect(card.textContent).not.toMatch(/NO_SHOW|CHECK_OUT|AWAY_TIMEOUT|REVERSED|REJECTED|OPEN|policy_version/)
})

function LocationProbe() {
  const location = useLocation()
  return <p data-testid="location">{`${location.pathname}${location.search}${location.hash}`}</p>
}

test('无申诉的可申诉条目直接进入信用页并定位该笔记录', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  session()
  const appealable: components['schemas']['Booking'] = {
    ...booking, id: 'appealable-booking', state: 'FINISHED', settle_reason: 'NO_SHOW',
    actions: { can_check_in: false, can_away: false, can_release: false, can_cancel: false },
    credit_entries: [{ id: 'cle_penalty', occurred_at: '2030-03-28T10:16:00+08:00', reason_code: 'NO_SHOW', delta: -5,
      description: '超过宽限期未签到', reversed: false, appealable: true }],
  }
  vi.stubGlobal('fetch', async () => Response.json({ items: [appealable], page: 0, size: 20, total: 1 }))
  render(<MemoryRouter initialEntries={['/student/bookings']}><Routes>
    <Route path="/student/bookings" element={<BookingsPage />} />
    <Route path="/student/credit" element={<LocationProbe />} />
  </Routes></MemoryRouter>)
  const link = await screen.findByRole('link', { name: '对此记录申诉' })
  expect(link.getAttribute('href')).toBe('/student/credit?entry=cle_penalty&appeal=1#credit-ledger')
  fireEvent.click(link)
  expect((await screen.findByTestId('location')).textContent).toBe('/student/credit?entry=cle_penalty&appeal=1#credit-ledger')
})

test('离座后刷新预约卡片，显示新生成的计分结果', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  session()
  const active: components['schemas']['Booking'] = {
    ...booking, id: 'active-booking', state: 'IN_USE',
    actions: { can_check_in: false, can_away: true, can_release: true, can_cancel: false },
  }
  const finished: components['schemas']['Booking'] = {
    ...active, state: 'FINISHED', settle_reason: 'CHECK_OUT',
    actions: { can_check_in: false, can_away: false, can_release: false, can_cancel: false },
  }
  const scored: components['schemas']['Booking'] = {
    ...finished,
    credit_entries: [{ id: 'cle_checkout', occurred_at: '2030-03-28T11:00:00+08:00', reason_code: 'CHECK_OUT', delta: 1,
      description: '主动离座释放', reversed: false, appealable: false }],
  }
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    if (init.method === 'POST') return Response.json(finished)
    if (url === '/api/v1/bookings/active-booking') return Response.json(scored)
    return Response.json({ items: [active], page: 0, size: 20, total: 1 })
  })
  vi.stubGlobal('fetch', fetcher)
  render(<MemoryRouter><BookingsPage /></MemoryRouter>)
  const card = (await screen.findByRole('heading', { name: '东区 E-01' })).closest('article')!
  fireEvent.click(within(card).getByRole('button', { name: '主动离座' }))
  expect(await within(card).findByText('本次计分：按时主动离座 +1 分')).toBeTruthy()
  expect(fetcher.mock.calls.some(([url, init]) => url === '/api/v1/bookings/active-booking' && init.method === 'GET')).toBe(true)
})
