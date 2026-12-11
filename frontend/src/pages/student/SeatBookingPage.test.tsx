import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { createMemoryRouter, RouterProvider } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import { apiPost } from '../../api/client'
import { mockFetch } from '../../api/weekTwoMock'
import { clearSession, writeSession } from '../../auth/session'
import StudentShell from '../StudentShell'
import BookingsPage from './BookingsPage'
import SeatBookingPage from './SeatBookingPage'

afterEach(() => {
  cleanup()
  clearSession()
  vi.unstubAllEnvs()
  vi.useRealTimers()
})

function renderStudent() {
  render(<RouterProvider router={createMemoryRouter([{
    path: '/student', Component: StudentShell, children: [{ index: true, Component: SeatBookingPage }, { path: 'bookings', Component: BookingsPage }],
  }], { initialEntries: ['/student'] })} />)
}

test('三次点击预约，单击打开我的预约，座位码签到和主动离座留痕', async () => {
  vi.setSystemTime(new Date('2030-03-18T09:50:00+08:00'))
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'true')
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  renderStudent()
  expect(screen.queryByText('演示/mock，未真实联调')).toBeNull()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  let bookingClicks = 0
  function click(element: HTMLElement) { bookingClicks++; fireEvent.click(element) }
  click(find)
  click(await screen.findByRole('button', { name: 'E-01 · 可约' }))
  expect(screen.getByRole('heading', { name: '确认预约信息' })).toBeTruthy()
  expect(screen.getByText(/提交预约后，请于开始时间后的签到宽限期内/)).toBeTruthy()
  expect(screen.getByRole<HTMLButtonElement>('button', { name: 'E-03 · 暂不开放' }).disabled).toBe(true)
  expect(screen.getByText('学生')).toBeTruthy()
  click(screen.getByRole('button', { name: '确认预约' }))
  expect(await screen.findByRole('heading', { name: '预约已提交' })).toBeTruthy()
  expect(bookingClicks).toBe(3)
  expect(screen.getByText('东区 · E-01 · 2030-03-18 10:00 – 11:00')).toBeTruthy()
  expect(screen.getByText(/请于 10:00 – 10:15 到达现场.*逾期未签到将自动释放座位并扣减信用分。/)).toBeTruthy()

  fireEvent.click(screen.getByRole('link', { name: '我的预约' }))
  const card = within((await screen.findAllByRole('heading', { name: '东区 · E-01' }))[0].closest('article')!)
  expect(screen.queryByText(/演示码|演示\/mock/)).toBeNull()
  const code = card.getByRole('textbox', { name: '现场座位码' })
  fireEvent.click(code)
  fireEvent.change(code, { target: { value: 'demo-E-01' } })
  fireEvent.click(card.getByRole('button', { name: '签到' }))
  expect(await card.findByText(/尚未到预约开始时间/)).toBeTruthy()
  expect(card.queryByText(/HTTP|PENDING_CHECKIN|追踪编号/)).toBeNull()
  expect(card.getByText('签到窗口：10:00 – 10:15（逾期未签到将自动释放并扣分）')).toBeTruthy()
  expect(card.getByText('到达座位后输入现场座位码即可完成签到。')).toBeTruthy()
  vi.setSystemTime(new Date('2030-03-18T10:00:00+08:00'))
  fireEvent.click(card.getByRole('button', { name: '签到' }))
  fireEvent.click(await card.findByRole('button', { name: '暂离' }))
  fireEvent.click(await card.findByRole('button', { name: '返回座位' }))
  await card.findByText('使用中')
  fireEvent.click(card.getByRole('button', { name: '主动离座' }))
  await card.findByText('已结束')
  fireEvent.click(card.getByText('查看释放来源'))
  expect(card.getByText('本人主动离座').closest('details')?.open).toBe(true)
  expect(card.queryByText(/CHECK_OUT/)).toBeNull()
})

test('北京时间当天已过的半小时选项不能用于查看或提交', async () => {
  vi.setSystemTime(new Date('2030-03-23T09:50:00+08:00'))
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const fetcher = vi.fn(mockFetch)
  vi.stubGlobal('fetch', fetcher)
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  expect(screen.getByRole<HTMLOptionElement>('option', { name: '09:30' }).disabled).toBe(true)
  const time = screen.getByRole<HTMLSelectElement>('combobox', { name: '开始时间' })
  expect(time.value).toBe('10:00')
  fireEvent.click(find)
  fireEvent.click(await screen.findByRole('button', { name: 'E-01 · 可约' }))
  vi.setSystemTime(new Date('2030-03-23T10:01:00+08:00'))
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  expect(screen.getByRole('alert').textContent).toMatch(/开始时间已过/)
  expect(fetcher.mock.calls.some(([url, init]) => url === '/api/v1/bookings' && init?.method === 'POST')).toBe(false)
})

test('409 直接显示真实原因、网络失败重复点击共用幂等键、点击备选重查后换座换键', async () => {
  vi.setSystemTime(new Date('2030-03-19T09:50:00+08:00'))
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const keys: string[] = []
  let failNetwork!: (error: Error) => void
  const unavailable = new Promise<Response>((_, reject) => { failNetwork = reject })
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    if (url === '/api/v1/bookings' && init.method === 'POST') {
      keys.push(new Headers(init.headers).get('Idempotency-Key')!)
      if (keys.length === 1) return unavailable
    }
    return mockFetch(url, init)
  })
  vi.stubGlobal('fetch', fetcher)
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  fireEvent.click(find)
  fireEvent.click(await screen.findByRole('button', { name: 'E-01 · 可约' }))
  const competitor = await mockFetch('/api/v1/auth/login', { method: 'POST', body: JSON.stringify({ username: 'student2', password: 'demo' }) })
  const { access_token } = await competitor.json()
  expect((await mockFetch('/api/v1/bookings', { method: 'POST', headers: { Authorization: `Bearer ${access_token}`,
    'Idempotency-Key': '01234567-89ab-7def-8901-23456789abcd' },
  body: JSON.stringify({ seat_id: 'seat_e1', slot_start: '2030-03-19T10:00:00+08:00', duration_minutes: 60 }) })).status).toBe(201)
  const submit = screen.getByRole('button', { name: '确认预约' })
  fireEvent.click(submit)
  fireEvent.click(submit)
  expect(keys).toHaveLength(1)
  failNetwork(new Error('测试网络中断'))
  await screen.findByRole('alert')
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  expect(await screen.findByText('该座位已被占用。请选择可用备选或重新查看座位。')).toBeTruthy()
  expect(screen.queryByText(/HTTP 409|SEAT_TAKEN/)).toBeNull()
  const eastOptions = screen.getAllByRole('button', { name: /查看备选：东区/ })
  vi.setSystemTime(new Date('2030-03-19T10:00:01+08:00'))
  fireEvent.click(eastOptions[0])
  expect(screen.getByText('此备选时段已不可用，请重新查看座位。')).toBeTruthy()
  expect(fetcher.mock.calls.filter(([url]) => url.startsWith('/api/v1/zones/zn_east/seats'))).toHaveLength(1)
  fireEvent.click(eastOptions[1])
  expect((await screen.findByRole<HTMLButtonElement>('button', { name: 'E-01 · 已占' })).disabled).toBe(true)
  fireEvent.click(screen.getByRole('button', { name: 'E-02 · 可约' }))
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  await screen.findByRole('heading', { name: '预约已提交' })
  expect(keys).toHaveLength(3)
  expect(keys[0]).toMatch(/^[a-f0-9]{8}-[a-f0-9]{4}-7[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$/)
  expect(keys[1]).toBe(keys[0])
  expect(keys[2]).not.toBe(keys[0])
})

test('取消选择保留查询结果，再次选择使用新座位', async () => {
  vi.setSystemTime(new Date('2030-03-20T09:50:00+08:00'))
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'true')
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  fireEvent.click(find)
  const first = await screen.findByRole('button', { name: 'E-01 · 可约' })
  fireEvent.click(first)
  expect(first.getAttribute('aria-pressed')).toBe('true')
  fireEvent.click(screen.getByRole('button', { name: '取消选择' }))
  expect(first.getAttribute('aria-pressed')).toBe('false')
  expect(screen.queryByRole('heading', { name: '确认预约信息' })).toBeNull()
  fireEvent.click(screen.getByRole('button', { name: 'E-02 · 可约' }))
  const confirmation = within(screen.getByRole('region', { name: '确认预约信息' }))
  expect(confirmation.getByText('E-02')).toBeTruthy()
  expect(confirmation.getByText('2030-03-20')).toBeTruthy()
  expect(confirmation.getByText('10:00 – 11:00')).toBeTruthy()
})

test('超出日期范围的时长不会发出查询或导致确认页崩溃', async () => {
  vi.setSystemTime(new Date('2030-03-21T09:50:00+08:00'))
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const fetcher = vi.fn(mockFetch)
  vi.stubGlobal('fetch', fetcher)
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  fireEvent.change(screen.getByRole('spinbutton', { name: '时长（分钟）' }), { target: { value: '9007199254740990' } })
  fireEvent.click(find)
  expect(screen.getByRole('alert').textContent).toMatch(/有效日期/)
  expect(fetcher.mock.calls.some(([url]) => /\/seats/.test(url))).toBe(false)
})


test.each([true, false])('跨日成功卡片显示结束日期，签到截止字段存在：%s', async (hasDeadline) => {
  vi.setSystemTime(new Date('2030-03-25T20:50:00+08:00'))
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const identity = { role: 'STUDENT' as const, access_token: 'token', expires_at: '2030-03-26T06:00:00+08:00', user: { id: 'student', display_name: '学生', credit_score: 100 } }
  writeSession(identity)
  vi.stubGlobal('fetch', async (url: string) => {
    if (url.startsWith('/api/v1/zones?')) return Response.json({ items: [{ id: 'night', name: '夜读区', open_from: '00:00', open_to: '23:59', seat_total: 1, seat_available: 1 }] })
    if (url.startsWith('/api/v1/zones/night/seats')) return Response.json({ seats: [{ id: 'night-01', label: 'N-01', status: 'AVAILABLE' }] })
    return Response.json({ id: 'night-booking', zone: { id: 'night', name: '夜读区' }, seat: { id: 'night-01', label: 'N-01' },
      slot: { start: '2030-03-25T23:30:00+08:00', end: '2030-03-26T00:30:00+08:00' }, state: 'PENDING_CHECKIN', policy_version: 12,
      ...(hasDeadline ? { check_in_deadline: '2030-03-25T23:45:00+08:00' } : {}),
      actions: { can_check_in: true, can_away: false, can_release: false, can_cancel: true },
    }, { status: 201 })
  })
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  fireEvent.change(screen.getByRole('combobox', { name: '开始时间' }), { target: { value: '23:30' } })
  fireEvent.click(find)
  fireEvent.click(await screen.findByRole('button', { name: 'N-01 · 可约' }))
  expect(screen.getByText('23:30 – 2030-03-26 00:30')).toBeTruthy()
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  expect(await screen.findByText('夜读区 · N-01 · 2030-03-25 23:30 – 2030-03-26 00:30')).toBeTruthy()
  expect(screen.getByText(hasDeadline ? /请于 23:30 – 23:45 到达现场/ : /请在预约开始后的签到宽限期内到达现场/)).toBeTruthy()
})
