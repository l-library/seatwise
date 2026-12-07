import { cleanup, fireEvent, render, screen, within } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import { clearSession, readSession } from '../auth/session'
import LoginPage from './LoginPage'

afterEach(() => { cleanup(); clearSession(); vi.unstubAllEnvs() })

test('即使生产配置了演示 flag，也不显示演示身份，真实登录 401 保留拒绝原因', async () => {
  vi.stubEnv('DEV', false)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'true')
  const fetcher = vi.fn(async () => Response.json({
    type: 'about:blank', title: '身份验证失败', status: 401, code: 'UNAUTHENTICATED', detail: '账号或密码不匹配。', trace_id: 'login-test',
  }, { status: 401, headers: { 'Content-Type': 'application/problem+json' } }))
  vi.stubGlobal('fetch', fetcher)
  render(<MemoryRouter><LoginPage /></MemoryRouter>)
  expect(screen.queryByText('演示/mock，未真实联调')).toBeNull()
  expect(screen.queryByText(/演示账号/)).toBeNull()
  fireEvent.change(screen.getByLabelText('账号'), { target: { value: 'student' } })
  fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'demo' } })
  fireEvent.click(screen.getByRole('button', { name: '登录' }))
  const error = within(await screen.findByRole('alert'))
  fireEvent.click(error.getByText('查看失败原因'))
  expect(error.getByText('账号或密码不匹配。').closest('details')?.open).toBe(true)
  expect(fetcher).toHaveBeenCalledWith('/api/v1/auth/login', expect.objectContaining({ method: 'POST' }))
  expect(readSession()).toBeNull()
})
