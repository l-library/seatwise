import { createBrowserRouter, redirect, replace, type RouteObject } from 'react-router'
import SessionBoundary from './SessionBoundary'
import { readSession } from '../auth/session'
import AdminShell from '../pages/AdminShell'
import LoginPage from '../pages/LoginPage'
import NotFoundPage from '../pages/NotFoundPage'
import OpsShell from '../pages/OpsShell'
import StudentShell from '../pages/StudentShell'
import AdminAppealsPage from '../pages/admin/AdminAppealsPage'
import FacilitiesPage from '../pages/admin/FacilitiesPage'
import OverviewPage from '../pages/admin/OverviewPage'
import PolicyPage from '../pages/admin/PolicyPage'
import BookingsPage from '../pages/student/BookingsPage'
import CreditPage from '../pages/student/CreditPage'
import SeatBookingPage from '../pages/student/SeatBookingPage'

export function requireSession(): void {
  if (readSession() === null) throw replace('/login')
}

export const routes: RouteObject[] = [
  { path: '/', loader: () => redirect('/login') },
  { path: '/login', Component: LoginPage },
  {
    loader: requireSession, Component: SessionBoundary,
    children: [
      {
        path: '/student', Component: StudentShell,
        children: [
          { index: true, Component: SeatBookingPage },
          { path: 'bookings', Component: BookingsPage },
          { path: 'credit', Component: CreditPage },
        ],
      },
      {
        path: '/admin', Component: AdminShell,
        children: [
          { index: true, Component: OverviewPage },
          { path: 'facilities', Component: FacilitiesPage },
          { path: 'policies', Component: PolicyPage },
          { path: 'appeals', Component: AdminAppealsPage },
        ],
      },
      { path: '/ops', Component: OpsShell },
    ],
  },
  { path: '*', Component: NotFoundPage },
]

export const router = createBrowserRouter(routes)
