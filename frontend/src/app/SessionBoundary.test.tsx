import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { createMemoryRouter, RouterProvider } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import { mockFetch } from '../api/weekTwoMock'
import { clearSession, readSession, writeSession } from '../auth/session'
import { routes } from './router'

const issue = (token: string) => ({ access_token: token, role: 'ADMIN' as const,
  expires_at: new Date(Date.now() + 8 * 3_600_000).toISOString(), user: { id: 'admin', display_name: '测试管理员', credit_score: 100 } })
const unauthorized = () => new Response(null, { status: 401 })
const panes = () => {
  window.history.replaceState(null, '', '/admin')
  const router = createMemoryRouter(routes, { initialEntries: ['/earlier', '/admin'] })
  render(<RouterProvider router={router} />)
  return router
}
const data = () => Response.json({ window: { from: '2030-03-01', to: '2030-03-02' }, metric_version: 'm2', metrics: [{ key: 'effective_utilization', value: 0.374, unit: 'ratio', coverage: 1 }] })

afterEach(() => { cleanup(); clearSession(); window.history.replaceState(null, '', '/'); vi.unstubAllEnvs(); vi.useRealTimers() })

test.each([
  ['/student/bookings', '/student/bookings'],
  ['/student/bookings?page=2#check-in', '/student/bookings?page=2#check-in'],
  ['/student/bookings?next=https%3A%2F%2Fexample.com&seat=%5CE-01#check-in', '/student/bookings?next=https%3A%2F%2Fexample.com&seat=%5CE-01#check-in'],
  ['/admin?tab=overview#metrics', '/student'],
])('未登录打开真实保护路由，登录后只回本角色深链：%s', async (target, expected) => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const fetcher = vi.fn(mockFetch)
  vi.stubGlobal('fetch', fetcher)
  const router = createMemoryRouter(routes, { initialEntries: [target] })
  render(<RouterProvider router={router} />)
  await screen.findByRole('button', { name: '登录' })
  expect(router.state.location.pathname).toBe('/login')
  expect(router.state.location.state.returnTo).toBe(target)
  expect(fetcher).not.toHaveBeenCalled()
  fireEvent.change(screen.getByLabelText('账号'), { target: { value: 'student' } })
  fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'demo' } })
  fireEvent.click(screen.getByRole('button', { name: '登录' }))
  await waitFor(() => {
    const location = router.state.location
    expect(location.pathname + location.search + location.hash).toBe(expected)
  })
  expect(screen.queryByText('登录状态已失效，请重新登录。')).toBeNull()
})

test.each([
  'https://example.com/student/bookings', '//example.com/student/bookings', '/student/../admin', '/student-other',
  `//${window.location.host}/student/bookings?x=1#signin`,
  `/\\${window.location.host}/student/bookings?x=1#signin`,
  `/%2f${window.location.host}/student/bookings?x=1#signin`,
  `/%5c${window.location.host}/student/bookings?x=1#signin`,
  `%2f%2f${window.location.host}/student/bookings?x=1#signin`,
])('真实登录路由拒绝不安全 returnTo：%s', async (returnTo) => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  vi.stubGlobal('fetch', mockFetch)
  const router = createMemoryRouter(routes, { initialEntries: [{ pathname: '/login', state: { returnTo } }] })
  render(<RouterProvider router={router} />)
  fireEvent.change(screen.getByLabelText('账号'), { target: { value: 'student' } })
  fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'demo' } })
  fireEvent.click(screen.getByRole('button', { name: '登录' }))
  await waitFor(() => expect(router.state.location.pathname).toBe('/student'))
})

test('删除重复 loader 后，已登录学生仍不能挂载管理员页面或请求管理数据', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const fetcher = vi.fn(mockFetch)
  vi.stubGlobal('fetch', fetcher)
  const login = await mockFetch('/api/v1/auth/login', { method: 'POST', body: JSON.stringify({ username: 'student', password: 'demo' }) })
  writeSession(await login.json())
  render(<RouterProvider router={createMemoryRouter(routes, { initialEntries: ['/admin'] })} />)
  expect(await screen.findByRole('heading', { name: '无权访问该页面' })).toBeTruthy()
  expect(fetcher).not.toHaveBeenCalled()
})

test('活动路由收到当前 bearer 401 后移除保护数据并替换而非追加历史', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const demo = await mockFetch('/api/v1/auth/login', { method: 'POST', body: JSON.stringify({ username: 'admin', password: 'demo' }) })
  writeSession(await demo.json())
  let overviewCalls = 0
  vi.stubGlobal('fetch', (url: string, init: RequestInit) => url.startsWith('/api/v1/admin/overview')
    ? Promise.resolve(++overviewCalls === 1 ? data() : unauthorized()) : mockFetch(url, init))
  const router = panes()
  await screen.findByText(/37\.4%/)
  fireEvent.click(screen.getByRole('button', { name: '应用筛选' }))
  await screen.findByRole('button', { name: '登录' })
  expect(router.state.location.pathname).toBe('/login')
  expect(router.state.historyAction).toBe('REPLACE')
  expect(screen.queryByText(/37\.4%/)).toBeNull()
  expect(readSession()).toBeNull()
  expect(screen.getByText('登录状态已失效，请重新登录。')).toBeTruthy()
  expect(window.sessionStorage.getItem('seatwise.auth.return_to')).toBe('/admin')
  await act(() => router.navigate(-1))
  expect(router.state.location.pathname).toBe('/earlier')
})

test('旧会话迟到的 401 不会清空后来在登录表单创建的新会话', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  writeSession(issue('old'))
  let endOld!: (value: Response) => void
  const old = new Promise<Response>((resolve) => { endOld = resolve })
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    if (url === '/api/v1/auth/login') return JSON.parse(String(init.body)).password === 'new' ? Response.json(issue('new')) : unauthorized()
    if (url.startsWith('/api/v1/admin/overview')) return new Headers(init.headers).get('Authorization') === 'Bearer old' ? old : data()
    if (url.startsWith('/api/v1/zones')) return Response.json({ items: [] })
    return Response.json({ window: { from: '2030-01-01', to: '2030-01-02' }, report_key: 'utilization', group_by: 'day', rows: [] })
  })
  vi.stubGlobal('fetch', fetcher)
  const router = panes()
  await waitFor(() => expect(fetcher.mock.calls.some(([url]) => url.startsWith('/api/v1/admin/overview'))).toBe(true))
  await act(() => router.navigate('/login'))
  fireEvent.change(screen.getByLabelText('账号'), { target: { value: 'admin' } })
  fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'wrong' } })
  fireEvent.click(screen.getByRole('button', { name: '登录' }))
  await screen.findByRole('alert')
  expect(router.state.location.pathname).toBe('/login')
  expect(router.state.historyAction).toBe('PUSH')
  expect(readSession()?.access_token).toBe('old')
  fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'new' } })
  fireEvent.click(screen.getByRole('button', { name: '登录' }))
  await screen.findByText(/37\.4%/)
  await act(async () => endOld(unauthorized()))
  expect(router.state.location.pathname).toBe('/admin')
  expect(readSession()?.access_token).toBe('new')
})

test('退出请求挂起时立即清理本地会话并替换路由，后续失败不影响退出', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const start = new Date('2030-03-18T09:00:00+08:00')
  vi.setSystemTime(start)
  writeSession(issue('expiring'))
  let fail!: (error: Error) => void
  const logout = new Promise<Response>((_, reject) => { fail = reject })
  vi.stubGlobal('fetch', (url: string) => url === '/api/v1/auth/logout' ? logout
    : Promise.resolve(url.startsWith('/api/v1/admin/overview') ? data() : Response.json({ items: [], rows: [] })))
  const router = panes()
  fireEvent.click(await screen.findByRole('button', { name: '退出登录' }))
  await screen.findByRole('button', { name: '登录' })
  expect(router.state.historyAction).toBe('REPLACE')
  expect(router.state.location.pathname).toBe('/login')
  expect(readSession()).toBeNull()
  expect(window.sessionStorage.getItem('seatwise.auth.session')).toBeNull()
  expect(screen.queryByText('登录状态已失效，请重新登录。')).toBeNull()
  await act(async () => fail(new Error('连接中断')))
  expect(router.state.location.pathname).toBe('/login')
})


test('活动会话超时自动回登录页并保留当前路径及筛选', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  vi.stubGlobal('fetch', (url: string) => Promise.resolve(url.startsWith('/api/v1/admin/overview') ? data() : Response.json({ items: [], rows: [] })))
  window.history.replaceState(null, '', '/admin?from=test#overview')
  writeSession({ ...issue('short'), expires_at: new Date(Date.now() + 1_000).toISOString() })
  const router = createMemoryRouter(routes, { initialEntries: ['/admin?from=test#overview'] })
  render(<RouterProvider router={router} />)
  await screen.findByText(/37\.4%/)
  await screen.findByText('登录状态已失效，请重新登录。', {}, { timeout: 2_000 })
  expect(router.state.location.pathname).toBe('/login')
  expect(window.sessionStorage.getItem('seatwise.auth.return_to')).toBe('/admin?from=test#overview')
})
