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
  const router = createMemoryRouter(routes, { initialEntries: ['/earlier', '/admin'] })
  render(<RouterProvider router={router} />)
  return router
}
const data = () => Response.json({ window: { from: '2030-03-01', to: '2030-03-02' }, metric_version: '保护数据', metrics: [] })

afterEach(() => { cleanup(); clearSession(); vi.unstubAllEnvs(); vi.useRealTimers() })

test('活动路由收到当前 bearer 401 后移除保护数据并替换而非追加历史', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const demo = await mockFetch('/api/v1/auth/login', { method: 'POST', body: JSON.stringify({ username: 'admin', password: 'demo' }) })
  writeSession(await demo.json())
  let overviewCalls = 0
  vi.stubGlobal('fetch', (url: string, init: RequestInit) => url.startsWith('/api/v1/admin/overview')
    ? Promise.resolve(++overviewCalls === 1 ? data() : unauthorized()) : mockFetch(url, init))
  const router = panes()
  await screen.findByText(/保护数据/)
  fireEvent.click(screen.getByRole('button', { name: '应用筛选' }))
  await screen.findByRole('button', { name: '登录' })
  expect(router.state.location.pathname).toBe('/login')
  expect(router.state.historyAction).toBe('REPLACE')
  expect(screen.queryByText(/保护数据/)).toBeNull()
  expect(readSession()).toBeNull()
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
  await screen.findByText(/保护数据/)
  await act(async () => endOld(unauthorized()))
  expect(router.state.location.pathname).toBe('/admin')
  expect(readSession()?.access_token).toBe('new')
})

test('退出请求失败时若会话已过期仍替换为登录路由', async () => {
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
  vi.setSystemTime(start.getTime() + 8 * 3_600_000)
  await act(async () => fail(new Error('连接中断')))
  await screen.findByRole('button', { name: '登录' })
  expect(router.state.historyAction).toBe('REPLACE')
  expect(router.state.location.pathname).toBe('/login')
})
