import { useSyncExternalStore } from 'react'
import type { components } from '../api/schema'

export type Role = components['schemas']['Role']
export type AuthSession = components['schemas']['AuthSession']

const rolePath: Record<Role, string> = { STUDENT: '/student', ADMIN: '/admin', OPERATOR: '/ops' }
const sessionKey = 'seatwise.auth.session'
const expiredKey = 'seatwise.auth.expired'
const returnToKey = 'seatwise.auth.return_to'
let session: AuthSession | null = null
let expiryTimer: number | undefined
const listeners = new Set<() => void>()

export const roleHome = (role: Role): string => rolePath[role]

function storage(key: string, value?: string | null): string | null {
  try {
    if (value === undefined) return window.sessionStorage.getItem(key)
    if (value === null) window.sessionStorage.removeItem(key)
    else window.sessionStorage.setItem(key, value)
  } catch { /* Storage is optional; the in-memory session still works. */ }
  return null
}

function validSession(value: unknown): value is AuthSession {
  if (!value || typeof value !== 'object') return false
  const candidate = value as AuthSession
  return typeof candidate.role === 'string' && Object.hasOwn(rolePath, candidate.role) &&
    typeof candidate.access_token === 'string' && /^[\x21-\x7e]+$/.test(candidate.access_token) &&
    typeof candidate.expires_at === 'string' && Number.isFinite(Date.parse(candidate.expires_at)) &&
    typeof candidate.user?.id === 'string' && Boolean(candidate.user.id) && typeof candidate.user.display_name === 'string' &&
    typeof candidate.user.credit_score === 'number' && Number.isFinite(candidate.user.credit_score)
}

export function subscribeSession(listener: () => void): () => void {
  listeners.add(listener)
  return () => { listeners.delete(listener) }
}

export function readSession(): AuthSession | null {
  return session
}

export function useSession(): AuthSession | null {
  return useSyncExternalStore(subscribeSession, readSession)
}

function scheduleExpiry(): void {
  window.clearTimeout(expiryTimer)
  if (!session) return
  const active = session
  const remaining = Date.parse(active.expires_at) - Date.now()
  if (remaining <= 0) return expireSession(active)
  // Browsers clamp longer delays to a signed 32-bit integer.
  expiryTimer = window.setTimeout(scheduleExpiry, Math.min(remaining, 2_147_483_647))
}

export function writeSession(value: AuthSession): string {
  if (!validSession(value) || !(Date.parse(value.expires_at) > Date.now())) {
    throw new Error('API 未返回有效的登录会话。')
  }
  session = value
  storage(sessionKey, JSON.stringify(value))
  scheduleExpiry()
  listeners.forEach((listener) => listener())
  return roleHome(value.role)
}

export function readLoginNotice() {
  return { expired: storage(expiredKey) === 'true', returnTo: storage(returnToKey) }
}

function clearLoginNotice(): void {
  storage(expiredKey, null)
  storage(returnToKey, null)
}

export function consumeLoginReturn(role: Role, fallback?: unknown): string {
  const returnTo = fallback ?? readLoginNotice().returnTo
  clearLoginNotice()
  const home = roleHome(role)
  if (typeof returnTo === 'string' && returnTo.startsWith('/') && !/^\/[\\/]/.test(returnTo)) {
    try {
      const target = new URL(returnTo, window.location.origin)
      if (target.origin === window.location.origin && (target.pathname === home || target.pathname.startsWith(`${home}/`))) {
        return target.pathname + target.search + target.hash
      }
    } catch { /* Invalid paths fall back to the role home. */ }
  }
  return home
}

export function clearSession(expected = session): void {
  if (expected !== session) return
  const hadSession = Boolean(session)
  session = null
  window.clearTimeout(expiryTimer)
  storage(sessionKey, null)
  clearLoginNotice()
  if (hadSession) listeners.forEach((listener) => listener())
}

export function expireSession(expected: AuthSession, returnTo = window.location.pathname + window.location.search + window.location.hash): void {
  if (expected !== session) return
  session = null
  window.clearTimeout(expiryTimer)
  storage(sessionKey, null)
  storage(expiredKey, 'true')
  storage(returnToKey, returnTo)
  listeners.forEach((listener) => listener())
}

function restoreSession(): void {
  let stored: unknown
  try { stored = JSON.parse(storage(sessionKey) ?? 'null') } catch { /* Discard malformed JSON. */ }
  if (!validSession(stored)) {
    storage(sessionKey, null)
    return
  }
  session = stored
  scheduleExpiry()
}

restoreSession()

export function authOptions(signal?: AbortSignal) {
  const active = readSession()
  return {
    signal,
    token: active?.access_token,
    onUnauthorized: () => { if (active) expireSession(active) },
  }
}
