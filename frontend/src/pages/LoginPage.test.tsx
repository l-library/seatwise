import { cleanup, fireEvent, render, screen, within } from '@testing-library/react'
import { createMemoryRouter, MemoryRouter, RouterProvider } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import { clearSession, readSession } from '../auth/session'
import LoginPage from './LoginPage'

afterEach(() => { cleanup(); clearSession(); vi.unstubAllEnvs() })

test('登录页不展示演示环境或演示账号提示', () => {
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'true')
  render(<MemoryRouter><LoginPage /></MemoryRouter>)
  expect(screen.queryByText(/演示/)).toBeNull()
  expect(screen.queryByText('student')).toBeNull()
  expect(screen.queryByText('admin')).toBeNull()
  expect(screen.queryByText('operator')).toBeNull()
})

test('登录页提供独立的签到设备入口', () => {
  render(<MemoryRouter><LoginPage /></MemoryRouter>)
  const deviceLink = screen.getByRole('link', { name: '签到设备' })
  expect(deviceLink.getAttribute('href')).toBe('/device')
  expect(deviceLink.className).toContain('min-h-11')
})

test('密码显示切换保留输入且不会提交表单', () => {
  const fetcher = vi.fn()
  vi.stubGlobal('fetch', fetcher)
  render(<MemoryRouter><LoginPage /></MemoryRouter>)
  const password = screen.getByLabelText<HTMLInputElement>('密码')
  fireEvent.change(password, { target: { value: 'demo' } })
  expect(password.type).toBe('password')
  fireEvent.click(screen.getByRole('button', { name: '显示密码' }))
  expect(password.type).toBe('text')
  expect(password.value).toBe('demo')
  expect(screen.getByRole('button', { name: '隐藏密码' }).getAttribute('aria-pressed')).toBe('true')
  fireEvent.click(screen.getByRole('button', { name: '隐藏密码' }))
  expect(password.type).toBe('password')
  expect(password.value).toBe('demo')
  expect(fetcher).not.toHaveBeenCalled()
})

test('生产环境不显示演示身份，真实登录 401 显示学生可读的中文原因', async () => {
  vi.stubEnv('DEV', false)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'true')
  const fetcher = vi.fn(async () => Response.json({
    type: 'about:blank', title: '身份验证失败', status: 401, code: 'UNAUTHENTICATED', detail: '账号或密码不匹配。', trace_id: 'login-test',
  }, { status: 401, headers: { 'Content-Type': 'application/problem+json' } }))
  vi.stubGlobal('fetch', fetcher)
  render(<MemoryRouter initialEntries={['/login']}><LoginPage /></MemoryRouter>)
  expect(screen.queryByText('演示环境')).toBeNull()
  expect(screen.queryByText(/演示账号/)).toBeNull()
  fireEvent.change(screen.getByLabelText('账号'), { target: { value: 'student' } })
  fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'demo' } })
  fireEvent.click(screen.getByRole('button', { name: '登录' }))
  const error = within(await screen.findByRole('alert'))
  expect(error.getByText('账号或密码不正确，请重新输入。')).toBeTruthy()
  expect(error.queryByText('技术信息')).toBeNull()
  expect(error.queryByRole('link', { name: '重新登录' })).toBeNull()
  expect(error.queryByText(/HTTP|UNAUTHENTICATED|login-test/)).toBeNull()
  expect(fetcher).toHaveBeenCalledWith('/api/v1/auth/login', expect.objectContaining({ method: 'POST' }))
  expect(readSession()).toBeNull()
})


test.each([
  ['/student/bookings?page=2#check-in', '/student/bookings?page=2#check-in'],
  ['/admin', '/student'], ['/student-other', '/student'],
  ['https://example.com/student', '/student'], ['//example.com/student', '/student'],
  ['/student/../admin', '/student'], ['/student/%2e%2e/admin', '/student'],
])('过期后重新登录，只回跳本角色页面：%s', async (returnTo, expected) => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  window.sessionStorage.setItem('seatwise.auth.expired', 'true')
  window.sessionStorage.setItem('seatwise.auth.return_to', returnTo)
  vi.stubGlobal('fetch', vi.fn(async () => Response.json({
    access_token: 'new-token', role: 'STUDENT', expires_at: new Date(Date.now() + 3_600_000).toISOString(),
    user: { id: 'student', display_name: '学生', credit_score: 100 },
  })))
  const router = createMemoryRouter([{ path: '/login', Component: LoginPage }, { path: '*', element: <p>已返回</p> }], { initialEntries: ['/login'] })
  render(<RouterProvider router={router} />)
  expect(screen.getByText('登录状态已失效，请重新登录。')).toBeTruthy()
  fireEvent.change(screen.getByLabelText('账号'), { target: { value: 'student' } })
  fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'demo' } })
  fireEvent.click(screen.getByRole('button', { name: '登录' }))
  await screen.findByText('已返回')
  const location = router.state.location
  expect(location.pathname + location.search + location.hash).toBe(expected)
  expect(window.sessionStorage.getItem('seatwise.auth.expired')).toBeNull()
  expect(window.sessionStorage.getItem('seatwise.auth.return_to')).toBeNull()
})
