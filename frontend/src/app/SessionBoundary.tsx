import { useEffect, useSyncExternalStore } from 'react'
import { Navigate, Outlet } from 'react-router'
import { clearSession, readSession, subscribeSession } from '../auth/session'

export default function SessionBoundary() {
  const session = useSyncExternalStore(subscribeSession, readSession)
  useEffect(() => {
    if (!session) return
    const timer = window.setTimeout(() => clearSession(session), Math.max(0, Date.parse(session.expires_at) - Date.now()))
    return () => window.clearTimeout(timer)
  }, [session])
  return session ? <Outlet /> : <Navigate to="/login" replace />
}
