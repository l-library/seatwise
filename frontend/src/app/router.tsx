import { createBrowserRouter, redirect, type RouteObject } from 'react-router'
import SessionBoundary from './SessionBoundary'
import AdminShell from '../pages/AdminShell'
import DevicePage from '../pages/DevicePage'
import LoginPage from '../pages/LoginPage'
import NotFoundPage from '../pages/NotFoundPage'
import OpsShell from '../pages/OpsShell'
import StudentShell from '../pages/StudentShell'
import AdminAppealsPage from '../pages/admin/AdminAppealsPage'
import FacilitiesPage from '../pages/admin/FacilitiesPage'
import OverviewPage from '../pages/admin/OverviewPage'
import PolicyPage from '../pages/admin/PolicyPage'
import UsersPage from '../pages/admin/UsersPage'
import BookingsPage from '../pages/student/BookingsPage'
import CreditPage from '../pages/student/CreditPage'
import SeatBookingPage from '../pages/student/SeatBookingPage'

export const routes: RouteObject[] = [
  { path: '/', loader: () => redirect('/login') },
  { path: '/login', Component: LoginPage },
  { path: '/device', Component: DevicePage },
  {
    Component: SessionBoundary,
    HydrateFallback: () => <p role="status">正在加载页面…</p>,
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
          { path: 'facilities/:zoneId/layout', lazy: async () => ({ Component: (await import('../pages/admin/SeatLayoutPage')).default }) },
          { path: 'policies', Component: PolicyPage },
          { path: 'simulations', lazy: async () => ({ Component: (await import('../pages/admin/SimulationPage')).default }) },
          { path: 'appeals', Component: AdminAppealsPage },
          { path: 'users', Component: UsersPage },
        ],
      },
      { path: '/ops', Component: OpsShell },
      { path: '/ops/controls', lazy: async () => ({ Component: (await import('../pages/OpsControlsPage')).default }) },
    ],
  },
  { path: '*', Component: NotFoundPage },
]

export const router = createBrowserRouter(routes)
