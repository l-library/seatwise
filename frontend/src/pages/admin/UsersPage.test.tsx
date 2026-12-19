import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import { apiGet, apiPost } from '../../api/client'
import { mockFetch } from '../../api/weekTwoMock'
import { clearSession, writeSession } from '../../auth/session'
import AdminShell from '../AdminShell'
import UsersPage from './UsersPage'

const password = 'student-password-123'
afterEach(() => { cleanup(); clearSession(); vi.unstubAllEnvs(); vi.unstubAllGlobals() })

async function setup() {
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'true')
  const session = await apiPost('/auth/login', { username: 'admin', password: 'demo' }, {})
  writeSession(session)
  render(<MemoryRouter><UsersPage /></MemoryRouter>)
  await screen.findByRole('button', { name: '停用 admin' })
  return session
}
function fillNewAccount(username: string) {
  fireEvent.click(screen.getByRole('button', { name: '创建账号' }))
  fireEvent.change(screen.getByLabelText('账号'), { target: { value: username } })
  fireEvent.change(screen.getByLabelText('展示名'), { target: { value: '新同学' } })
  fireEvent.change(screen.getByLabelText('初始密码'), { target: { value: password } })
}

test('列表展示角色和启停状态，仅创建学生，停用撤销会话，启用不恢复旧会话', async () => {
  const admin = await setup()
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '停用 admin' }).disabled).toBe(true)
  fillNewAccount('Ui.Student')
  expect(screen.queryByRole('combobox')).toBeNull()
  fireEvent.click(screen.getByRole('button', { name: '创建学生账号' }))
  await screen.findByText('学生账号 ui.student 已创建。')
  const student = await apiPost('/auth/login', { username: 'UI.STUDENT', password }, {})
  expect(student.role).toBe('STUDENT')
  fireEvent.click(await screen.findByRole('button', { name: '停用 ui.student' }))
  fireEvent.change(screen.getByLabelText('操作理由'), { target: { value: '离校停用' } })
  fireEvent.click(screen.getByRole('button', { name: '确认停用' }))
  await screen.findByText('ui.student 已停用。')
  await expect(apiGet('/auth/me', { token: student.access_token })).rejects.toMatchObject({ status: 401 })
  await expect(apiPost('/auth/login', { username: 'ui.student', password }, {})).rejects.toMatchObject({ status: 401 })
  fireEvent.click(await screen.findByRole('button', { name: '启用 ui.student' }))
  fireEvent.change(screen.getByLabelText('操作理由'), { target: { value: '返校启用' } })
  fireEvent.click(screen.getByRole('button', { name: '确认启用' }))
  await screen.findByText('ui.student 已启用。')
  await expect(apiGet('/auth/me', { token: student.access_token })).rejects.toMatchObject({ status: 401 })
  expect((await apiPost('/auth/login', { username: 'ui.student', password }, {})).role).toBe('STUDENT')
  expect((await apiGet('/admin/users', { token: admin.access_token })).items.find((user) => user.id === 'ui.student')?.enabled).toBe(true)
})

test('拒绝无效输入，展示重复账号错误，修改后可继续创建', async () => {
  await setup()
  fillNewAccount('bad account')
  const pattern = screen.getByLabelText<HTMLInputElement>('账号').pattern
  expect(new RegExp(`^(?:${pattern})$`, 'v').test('bad account')).toBe(false)
  const button = screen.getByRole('button', { name: '创建学生账号' })
  fireEvent.submit(button.closest('form')!)
  expect((await screen.findByRole('alert')).textContent).toContain('请填写有效账号')
  fireEvent.change(screen.getByLabelText('账号'), { target: { value: 'student' } })
  fireEvent.click(button)
  await screen.findByText('该账号已存在，请使用其他账号。')
  fireEvent.change(screen.getByLabelText('账号'), { target: { value: 'ui.other' } })
  fireEvent.click(button)
  await screen.findByText('学生账号 ui.other 已创建。')
})

test('失败后重试沿用幂等键，分页向服务器请求下一页', async () => {
  vi.stubEnv('DEV', false)
  let failed = false
  const writes: RequestInit[] = []
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    if (url.startsWith('/api/v1/admin/users?')) return Response.json({ items: [{ id: 'admin', username: 'admin', display_name: '陈管理员', role: 'ADMIN', enabled: true }], page: 0, size: 20, total: 21 })
    if (url === '/api/v1/admin/users' && init.method === 'POST') {
      writes.push(init)
      if (!failed) { failed = true; return new Response(null, { status: 503, statusText: '暂时不可用' }) }
    }
    return mockFetch(url, init)
  })
  vi.stubGlobal('fetch', fetcher)
  const admin = await apiPost('/auth/login', { username: 'admin', password: 'demo' }, {})
  writeSession(admin)
  render(<MemoryRouter><UsersPage /></MemoryRouter>)
  fireEvent.click(await screen.findByRole('button', { name: '下一页' }))
  await vi.waitFor(() => expect(fetcher.mock.calls.some(([url]) => url.includes('page=1'))).toBe(true))
  fillNewAccount('ui.retry')
  fireEvent.click(screen.getByRole('button', { name: '创建学生账号' }))
  await screen.findByRole('alert')
  fireEvent.click(screen.getByRole('button', { name: '创建学生账号' }))
  await screen.findByText('学生账号 ui.retry 已创建。')
  expect(writes).toHaveLength(2)
  expect(new Headers(writes[0].headers).get('Idempotency-Key')).toBe(new Headers(writes[1].headers).get('Idempotency-Key'))
  expect(new Headers(writes[0].headers).get('Authorization')).toBe(`Bearer ${admin.access_token}`)
})

test('管理导航有用户管理入口，学生不能访问管理端或用户接口', async () => {
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'true')
  const admin = await apiPost('/auth/login', { username: 'admin', password: 'demo' }, {})
  writeSession(admin)
  const view = render(<MemoryRouter><AdminShell /></MemoryRouter>)
  expect(screen.getByRole('link', { name: '用户管理' }).getAttribute('href')).toBe('/admin/users')
  view.unmount()
  const student = await apiPost('/auth/login', { username: 'student', password: 'demo' }, {})
  writeSession(student)
  render(<MemoryRouter><AdminShell /></MemoryRouter>)
  expect(screen.queryByRole('link', { name: '用户管理' })).toBeNull()
  await expect(apiGet('/admin/users', { token: student.access_token })).rejects.toMatchObject({ status: 403 })
})
