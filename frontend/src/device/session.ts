import { useSyncExternalStore } from 'react'
import type { components } from '../api/schema'

export type DeviceSession = components['schemas']['DeviceSession']

const deviceSessionKey = 'seatwise.device.session'
const deviceExpiredKey = 'seatwise.device.expired'
let deviceSession: DeviceSession | null = null
let deviceExpiryTimer: number | undefined
const deviceListeners = new Set<() => void>()

function deviceStorage(key: string, value?: string | null): string | null {
  try {
    if (value === undefined) return window.sessionStorage.getItem(key)
    if (value === null) window.sessionStorage.removeItem(key)
    else window.sessionStorage.setItem(key, value)
  } catch { /* Storage is optional; the in-memory device session still works. */ }
  return null
}

function validDeviceSession(value: unknown): value is DeviceSession {
  if (!value || typeof value !== 'object') return false
  const candidate = value as DeviceSession
  return typeof candidate.device_token === 'string' && /^[\x21-\x7e]+$/.test(candidate.device_token) &&
    typeof candidate.expires_at === 'string' && Number.isFinite(Date.parse(candidate.expires_at)) &&
    typeof candidate.device?.id === 'string' && Boolean(candidate.device.id) &&
    typeof candidate.device.device_code === 'string' && Boolean(candidate.device.device_code) &&
    typeof candidate.device.zone?.id === 'string' && Boolean(candidate.device.zone.id) &&
    typeof candidate.device.zone.name === 'string' && Boolean(candidate.device.zone.name)
}

export function subscribeDeviceSession(listener: () => void): () => void {
  deviceListeners.add(listener)
  return () => { deviceListeners.delete(listener) }
}

export function readDeviceSession(): DeviceSession | null {
  return deviceSession
}

export function useDeviceSession(): DeviceSession | null {
  return useSyncExternalStore(subscribeDeviceSession, readDeviceSession)
}

export function readDeviceExpiredNotice(): boolean {
  return deviceStorage(deviceExpiredKey) === 'true'
}

function notifyDevice(): void {
  deviceListeners.forEach((listener) => listener())
}

function scheduleDeviceExpiry(): void {
  window.clearTimeout(deviceExpiryTimer)
  if (!deviceSession) return
  const active = deviceSession
  const remaining = Date.parse(active.expires_at) - Date.now()
  if (remaining <= 0) return expireDeviceSession(active)
  deviceExpiryTimer = window.setTimeout(scheduleDeviceExpiry, Math.min(remaining, 2_147_483_647))
}

export function writeDeviceSession(value: DeviceSession): void {
  if (!validDeviceSession(value) || !(Date.parse(value.expires_at) > Date.now())) {
    throw new Error('API 未返回有效的设备会话。')
  }
  deviceSession = value
  deviceStorage(deviceSessionKey, JSON.stringify(value))
  deviceStorage(deviceExpiredKey, null)
  scheduleDeviceExpiry()
  notifyDevice()
}

export function clearDeviceSession(expected = deviceSession): void {
  if (expected !== deviceSession) return
  const hadSession = Boolean(deviceSession)
  deviceSession = null
  window.clearTimeout(deviceExpiryTimer)
  deviceStorage(deviceSessionKey, null)
  deviceStorage(deviceExpiredKey, null)
  if (hadSession) notifyDevice()
}

export function expireDeviceSession(expected: DeviceSession): void {
  if (expected !== deviceSession) return
  deviceSession = null
  window.clearTimeout(deviceExpiryTimer)
  deviceStorage(deviceSessionKey, null)
  deviceStorage(deviceExpiredKey, 'true')
  notifyDevice()
}

function restoreDeviceSession(): void {
  let stored: unknown
  try { stored = JSON.parse(deviceStorage(deviceSessionKey) ?? 'null') } catch { /* Discard malformed JSON. */ }
  if (!validDeviceSession(stored)) {
    deviceStorage(deviceSessionKey, null)
    return
  }
  if (!(Date.parse(stored.expires_at) > Date.now())) {
    deviceStorage(deviceSessionKey, null)
    deviceStorage(deviceExpiredKey, 'true')
    return
  }
  deviceSession = stored
  scheduleDeviceExpiry()
}

restoreDeviceSession()

export function deviceOptions(signal?: AbortSignal) {
  const active = readDeviceSession()
  return {
    signal,
    deviceToken: active?.device_token,
    onUnauthorized: () => { if (active) expireDeviceSession(active) },
  }
}
