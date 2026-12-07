import type { components } from '../api/schema'

export type Role = components['schemas']['Role']
export type AuthSession = components['schemas']['AuthSession']

const rolePath: Record<Role, string> = { STUDENT: '/student', ADMIN: '/admin', OPERATOR: '/ops' }
// Keep the bearer token out of persistent browser storage.
let session: AuthSession | null = null
const listeners = new Set<() => void>()

export function subscribeSession(listener: () => void): () => void {
  listeners.add(listener)
  return () => { listeners.delete(listener) }
}

export function readSession(): AuthSession | null {
  return session && Date.parse(session.expires_at) > Date.now() ? session : null
}

export function writeSession(value: AuthSession): string {
  if (!value || !Object.hasOwn(rolePath, value.role) ||
    typeof value.access_token !== 'string' || !/^[\x21-\x7e]+$/.test(value.access_token) ||
    !(Date.parse(value.expires_at) > Date.now()) || typeof value.user?.id !== 'string' || !value.user.id ||
    typeof value.user.display_name !== 'string') {
    throw new Error('API 未返回有效的登录会话。')
  }
  session = value
  listeners.forEach((listener) => listener())
  return rolePath[value.role]
}

export function clearSession(expected = session): void {
  if (!session || session !== expected) return
  session = null
  listeners.forEach((listener) => listener())
}

export function authOptions(signal?: AbortSignal) {
  const active = readSession()
  if (!active) clearSession()
  return {
    signal,
    token: active?.access_token,
    onUnauthorized: () => { if (active) clearSession(active) },
  }
}
