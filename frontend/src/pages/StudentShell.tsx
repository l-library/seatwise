import { Outlet } from 'react-router'
import { readSession } from '../auth/session'
import ForbiddenPage from './ForbiddenPage'
import PageFrame from './PageFrame'

const links = [
  { to: '/student', label: '找座预约' },
  { to: '/student/bookings', label: '我的预约' },
  { to: '/student/credit', label: '信用与申诉' },
]

export default function StudentShell() {
  if (readSession()?.role !== 'STUDENT') return <ForbiddenPage />
  return <PageFrame title="学生端" links={links}><Outlet /></PageFrame>
}
