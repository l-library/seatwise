import { act, cleanup, render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, test } from 'vitest'
import { clearSession, roleHome, writeSession, type Role } from '../auth/session'
import NotFoundPage from './NotFoundPage'

afterEach(() => { cleanup(); clearSession() })

test.each([undefined, 'STUDENT', 'ADMIN', 'OPERATOR'] as const)('页面不存在（404） 导航按登录角色返回首页：%s', (role?: Role) => {
  if (role) writeSession({ role, access_token: 'token', expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: 'user', display_name: '用户', credit_score: 100 } })
  render(<MemoryRouter><NotFoundPage /></MemoryRouter>)
  expect(screen.getByRole('heading', { name: '页面不存在（404）' })).toBeTruthy()
  expect(screen.getByRole('link', { name: role ? '返回首页' : '返回登录页' }).getAttribute('href')).toBe(role ? roleHome(role) : '/login')
})


test('身份清除后返回入口自动更新为登录页', () => {
  writeSession({ role: 'ADMIN', access_token: 'token', expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: 'admin', display_name: '管理员', credit_score: 100 } })
  render(<MemoryRouter><NotFoundPage /></MemoryRouter>)
  expect(screen.getByRole('link', { name: '返回首页' }).getAttribute('href')).toBe('/admin')
  act(() => clearSession())
  expect(screen.getByRole('link', { name: '返回登录页' }).getAttribute('href')).toBe('/login')
})
