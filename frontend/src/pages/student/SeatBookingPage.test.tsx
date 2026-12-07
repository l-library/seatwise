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
  click(screen.getByRole('button', { name: '确认预约' }))
  expect(await screen.findByRole('heading', { name: '预约已提交' })).toBeTruthy()
  expect(bookingClicks).toBe(3)

  fireEvent.click(screen.getByRole('link', { name: '我的预约' }))
  const card = within((await screen.findAllByRole('heading', { name: '东区 · E-01' }))[0].closest('article')!)
  expect(screen.queryByText(/演示码|演示\/mock/)).toBeNull()
  const code = card.getByRole('textbox', { name: '现场座位码' })
  fireEvent.click(code)
  fireEvent.change(code, { target: { value: 'demo-E-01' } })
  fireEvent.click(card.getByRole('button', { name: '签到' }))
  fireEvent.click(await card.findByText('查看拒绝原因'))
  expect(card.getByText(/尚未到预约开始时间/)).toBeTruthy()
  vi.setSystemTime(new Date('2030-03-18T10:00:00+08:00'))
  fireEvent.click(card.getByRole('button', { name: '签到' }))
  fireEvent.click(await card.findByRole('button', { name: '暂离' }))
  fireEvent.click(await card.findByRole('button', { name: '返回座位' }))
  await card.findByText('使用中')
  fireEvent.click(card.getByRole('button', { name: '主动离座' }))
  await card.findByText('已结束')
  fireEvent.click(card.getByText('查看释放来源'))
  expect(card.getByText('本人主动离座（CHECK_OUT）').closest('details')?.open).toBe(true)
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

test('409 展开真实原因、网络失败重复点击共用幂等键、点击备选重查后换座换键', async () => {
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
  fireEvent.click(await screen.findByText('查看拒绝原因'))
  expect(screen.getByText('该座位已被占用。请选择可用备选或重新查看座位。').closest('details')?.open).toBe(true)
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
