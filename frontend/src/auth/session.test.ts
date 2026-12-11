import { afterEach, expect, test, vi } from 'vitest'

const issue = () => ({ access_token: 'valid-token', role: 'STUDENT' as const,
  expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: 'student', display_name: '学生', credit_score: 100 } })

afterEach(async () => {
  vi.restoreAllMocks()
  const auth = await import('./session')
  auth.clearSession()
  window.sessionStorage.clear()
  vi.useRealTimers()
})

test('会话写入标签页存储，模块重新加载后恢复同一身份，主动退出清空存储', async () => {
  const auth = await import('./session')
  const value = issue()
  expect(auth.writeSession(value)).toBe('/student')
  expect(JSON.parse(window.sessionStorage.getItem('seatwise.auth.session')!)).toEqual(value)
  vi.resetModules()
  const reloaded = await import('./session')
  expect(reloaded.readSession()).toEqual(value)
  reloaded.clearSession()
  expect(window.sessionStorage.getItem('seatwise.auth.session')).toBeNull()
  expect(window.sessionStorage.getItem('seatwise.auth.expired')).toBeNull()
  expect(reloaded.roleHome('ADMIN')).toBe('/admin')
  expect(reloaded.roleHome('OPERATOR')).toBe('/ops')
})

test.each(['{', '{}', JSON.stringify({ ...issue(), role: 'ROOT' }), JSON.stringify({ ...issue(), access_token: 'bad\ntoken' }),
  JSON.stringify({ ...issue(), user: null }), JSON.stringify({ ...issue(), expires_at: 'invalid' })])('损坏的存储不会恢复会话：%s', async (stored) => {
  vi.resetModules()
  window.sessionStorage.setItem('seatwise.auth.session', stored)
  expect((await import('./session')).readSession()).toBeNull()
})

test('过期的存储不恢复，记录过期提示与当前完整路径', async () => {
  vi.resetModules()
  window.history.replaceState(null, '', '/student/credit?page=2#appeals')
  window.sessionStorage.setItem('seatwise.auth.session', JSON.stringify({ ...issue(), expires_at: new Date(Date.now() - 1).toISOString() }))
  const auth = await import('./session')
  expect(auth.readSession()).toBeNull()
  expect(window.sessionStorage.getItem('seatwise.auth.session')).toBeNull()
  expect(window.sessionStorage.getItem('seatwise.auth.expired')).toBe('true')
  expect(window.sessionStorage.getItem('seatwise.auth.return_to')).toBe('/student/credit?page=2#appeals')
  window.history.replaceState(null, '', '/')
})

test('旧 401 不影响新会话，当前 401 标记过期，主动退出移除回跳标记', async () => {
  const auth = await import('./session')
  auth.writeSession(issue())
  const old = auth.authOptions()
  auth.writeSession({ ...issue(), access_token: 'new-token' })
  old.onUnauthorized()
  expect(auth.readSession()?.access_token).toBe('new-token')
  expect(window.sessionStorage.getItem('seatwise.auth.expired')).toBeNull()
  auth.authOptions().onUnauthorized()
  expect(auth.readSession()).toBeNull()
  expect(window.sessionStorage.getItem('seatwise.auth.expired')).toBe('true')
  auth.clearSession()
  expect(window.sessionStorage.getItem('seatwise.auth.return_to')).toBeNull()
})

test('存储被禁用时仍可使用内存会话并退出', async () => {
  const auth = await import('./session')
  vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => { throw new Error('disabled') })
  auth.writeSession(issue())
  expect(auth.readSession()?.user.id).toBe('student')
  vi.spyOn(Storage.prototype, 'removeItem').mockImplementation(() => { throw new Error('disabled') })
  auth.clearSession()
  expect(auth.readSession()).toBeNull()
})


test('整页重载时演示身份也能恢复，退出后演示接口拒绝旧 token', async () => {
  const { mockFetch } = await import('../api/weekTwoMock')
  const response = await mockFetch('/api/v1/auth/login', { method: 'POST', body: JSON.stringify({ username: 'student', password: 'demo' }) })
  const session = await response.json()
  const auth = await import('./session')
  auth.writeSession(session)
  vi.resetModules()
  const reloaded = await import('../api/weekTwoMock')
  const headers = { Authorization: `Bearer ${session.access_token}` }
  expect((await reloaded.mockFetch('/api/v1/credit/account', { headers })).status).toBe(200)
  expect((await reloaded.mockFetch('/api/v1/auth/logout', { method: 'POST', headers })).status).toBe(204)
  expect((await reloaded.mockFetch('/api/v1/credit/account', { headers })).status).toBe(401)
})


test('会话快照读取不写存储也不通知订阅者，过期由定时事件清理', async () => {
  vi.useFakeTimers()
  const auth = await import('./session')
  const value = { ...issue(), expires_at: new Date(Date.now() + 1_000).toISOString() }
  auth.writeSession(value)
  const notified = vi.fn()
  const unsubscribe = auth.subscribeSession(notified)
  const setItem = vi.spyOn(Storage.prototype, 'setItem')
  const removeItem = vi.spyOn(Storage.prototype, 'removeItem')
  vi.setSystemTime(Date.now() + 2_000)
  expect(auth.readSession()).toBe(value)
  expect(auth.readSession()).toBe(value)
  expect(setItem).not.toHaveBeenCalled()
  expect(removeItem).not.toHaveBeenCalled()
  expect(notified).not.toHaveBeenCalled()
  await vi.advanceTimersByTimeAsync(1_000)
  expect(auth.readSession()).toBeNull()
  expect(notified).toHaveBeenCalledTimes(1)
  expect(auth.readLoginNotice().expired).toBe(true)
  unsubscribe()
})

test('旧会话到期事件不能移除后来创建的新会话', async () => {
  vi.useFakeTimers()
  const auth = await import('./session')
  const old = { ...issue(), expires_at: new Date(Date.now() + 1_000).toISOString() }
  auth.writeSession(old)
  const current = issue()
  auth.writeSession(current)
  auth.expireSession(old, '/admin')
  await vi.advanceTimersByTimeAsync(1_000)
  expect(auth.readSession()).toBe(current)
  expect(auth.readLoginNotice().expired).toBe(false)
})
