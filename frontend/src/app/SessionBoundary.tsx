import { Navigate, Outlet, useLocation } from 'react-router'
import { useSession } from '../auth/session'

export default function SessionBoundary() {
  const session = useSession()
  const location = useLocation()
  return session ? <Outlet /> : <Navigate to="/login" replace state={{ returnTo: location.pathname + location.search + location.hash }} />
}
