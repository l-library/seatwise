import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { createMemoryRouter, MemoryRouter, RouterProvider } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import type { components } from '../api/schema'
import { routes } from '../app/router'
import { clearSession, readSession, writeSession } from '../auth/session'
import { clearDeviceSession, readDeviceSession, writeDeviceSession } from '../device/session'
import DevicePage from './DevicePage'

vi.mock('qrcode', () => ({ toDataURL: vi.fn(async (text: string) => `data:image/png;base64,${text}`) }))

const zone = { id: 'east', name: '东区' }
const deviceSession: components['schemas']['DeviceSession'] = {
  device_token: 'device-token-1', expires_at: new Date(Date.now() + 12 * 3_600_000).toISOString(),
  device: { id: 'dev-east', device_code: 'terminal-east', zone },
}
const qrResponse = (token: string): components['schemas']['DeviceQrToken'] => ({
  qr_token: token, issued_at: new Date(Date.now()).toISOString(), expires_at: new Date(Date.now() + 60_000).toISOString(),
  ttl_seconds: 60, zone,
})
const studentSession = () => ({
  access_token: 'student-token', role: 'STUDENT' as const, expires_at: new Date(Date.now() + 3_600_000).toISOString(),
  user: { id: 'student', display_name: '学生', credit_score: 100 },
})

afterEach(() => {
  cleanup()
  clearSession()
  clearDeviceSession()
  window.sessionStorage.clear()
  vi.useRealTimers()
  vi.unstubAllGlobals()
  vi.unstubAllEnvs()
})

test('/device 独立于用户会话守卫，设备登录只用 X-Device-Token 且不覆盖用户会话', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  writeSession(studentSession())
  const calls: { url: string; headers: Headers; body?: string }[] = []
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    const headers = new Headers(init.headers)
    calls.push({ url, headers, body: typeof init.body === 'string' ? init.body : undefined })
    expect(headers.get('Authorization')).toBeNull()
    if (url === '/api/v1/device/auth/login') return Response.json(deviceSession)
    if (url === '/api/v1/device/qr-token') return Response.json(qrResponse('qr-token-1'))
    if (url === '/api/v1/device/auth/logout') return new Response(null, { status: 204 })
    throw new Error(`unexpected request ${url}`)
  })
  vi.stubGlobal('fetch', fetcher)
  const router = createMemoryRouter(routes, { initialEntries: ['/device'] })
  render(<RouterProvider router={router} />)
  expect(router.state.location.pathname).toBe('/device')
  expect(screen.queryByRole('button', { name: '登录' })).toBeNull()
  expect(screen.getByRole('button', { name: '登录设备' }).className).toContain('min-h-12')
  fireEvent.change(screen.getByLabelText('设备代码'), { target: { value: ' terminal-east ' } })
  fireEvent.change(screen.getByLabelText('设备密钥'), { target: { value: 'device-secret' } })
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: '登录设备' })) })
  expect(await screen.findByText('设备代码：terminal-east')).toBeTruthy()
  expect(screen.getByRole('img', { name: '东区 签到二维码' }).getAttribute('src')).toContain('qr-token-1')
  expect(JSON.parse(calls[0].body!)).toEqual({ device_code: 'terminal-east', secret: 'device-secret' })
  expect(calls[1].headers.get('X-Device-Token')).toBe('device-token-1')
  expect(readDeviceSession()?.device_token).toBe('device-token-1')
  expect(window.sessionStorage.getItem('seatwise.device.session')).toContain('device-token-1')
  expect(readSession()?.access_token).toBe('student-token')
  expect(window.sessionStorage.getItem('seatwise.auth.session')).toContain('student-token')
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: '退出设备' })) })
  expect(calls[2].url).toBe('/api/v1/device/auth/logout')
  expect(calls[2].headers.get('X-Device-Token')).toBe('device-token-1')
  expect(readDeviceSession()).toBeNull()
  expect(window.sessionStorage.getItem('seatwise.device.session')).toBeNull()
  expect(readSession()?.access_token).toBe('student-token')
  expect(screen.getByRole('heading', { name: '签到设备' })).toBeTruthy()
})

test('设备登录失败只显示通用中文原因，不写入设备或用户会话', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  vi.stubGlobal('fetch', vi.fn(async () => Response.json({
    type: 'about:blank', title: '身份验证失败', status: 401, code: 'UNAUTHENTICATED',
    detail: 'device terminal-east disabled by operator', trace_id: 'device-trace-secret',
  }, { status: 401, headers: { 'Content-Type': 'application/problem+json' } })))
  render(<MemoryRouter><DevicePage /></MemoryRouter>)
  fireEvent.change(screen.getByLabelText('设备代码'), { target: { value: 'terminal-east' } })
  fireEvent.change(screen.getByLabelText('设备密钥'), { target: { value: 'wrong-secret' } })
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: '登录设备' })) })
  const alert = screen.getByRole('alert')
  expect(alert.textContent).toBe('设备代码或密钥不正确。')
  expect(alert.textContent).not.toMatch(/disabled|terminal-east|device-trace-secret|401/)
  expect(readDeviceSession()).toBeNull()
  expect(window.sessionStorage.getItem('seatwise.device.session')).toBeNull()
  expect(window.sessionStorage.getItem('seatwise.auth.session')).toBeNull()
})

test('设备二维码显示有效期倒计时，到期前自动刷新并支持手动刷新', async () => {
  vi.useFakeTimers()
  vi.setSystemTime(new Date('2030-01-01T00:00:00Z'))
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  writeDeviceSession({ ...deviceSession, expires_at: new Date(Date.now() + 12 * 3_600_000).toISOString() })
  let issued = 0
  const qrRequests: string[] = []
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    const headers = new Headers(init.headers)
    if (url === '/api/v1/device/qr-token') {
      expect(headers.get('X-Device-Token')).toBe('device-token-1')
      expect(headers.get('Authorization')).toBeNull()
      qrRequests.push(String(++issued))
      return Response.json(qrResponse(`qr-token-${issued}`))
    }
    throw new Error(`unexpected request ${url}`)
  })
  vi.stubGlobal('fetch', fetcher)
  render(<MemoryRouter><DevicePage /></MemoryRouter>)
  await act(async () => { await vi.advanceTimersByTimeAsync(0) })
  expect(screen.getByText('60 秒后自动刷新')).toBeTruthy()
  expect(screen.getByRole('img', { name: '东区 签到二维码' }).getAttribute('src')).toContain('qr-token-1')
  await act(async () => { await vi.advanceTimersByTimeAsync(56_000) })
  expect(issued).toBe(2)
  expect(screen.getByRole('img', { name: '东区 签到二维码' }).getAttribute('src')).toContain('qr-token-2')
  expect(screen.getByText('60 秒后自动刷新')).toBeTruthy()
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: '刷新二维码' })) })
  expect(issued).toBe(3)
  expect(screen.getByRole('img', { name: '东区 签到二维码' }).getAttribute('src')).toContain('qr-token-3')
})

test('设备令牌失效时返回登录页并提示重新登录，不泄露接口内部原因', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  writeDeviceSession(deviceSession)
  vi.stubGlobal('fetch', vi.fn(async () => Response.json({
    type: 'about:blank', title: '身份验证失败', status: 401, code: 'UNAUTHENTICATED',
    detail: 'device_session expired for terminal-east', trace_id: 'qr-trace-secret',
  }, { status: 401, headers: { 'Content-Type': 'application/problem+json' } })))
  render(<MemoryRouter><DevicePage /></MemoryRouter>)
  expect(await screen.findByText('设备登录已过期，请重新登录。')).toBeTruthy()
  expect(screen.getByRole('button', { name: '登录设备' })).toBeTruthy()
  expect(screen.queryByText(/device_session|terminal-east|qr-trace-secret|401/)).toBeNull()
  expect(readDeviceSession()).toBeNull()
  expect(window.sessionStorage.getItem('seatwise.device.session')).toBeNull()
  expect(screen.queryByText('东区')).toBeNull()
})
