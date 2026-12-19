import { Outlet } from 'react-router'
import { readSession } from '../auth/session'
import ForbiddenPage from './ForbiddenPage'
import PageFrame from './PageFrame'

const links = [
  { to: '/admin', label: '运营看板' },
  { to: '/admin/facilities', label: '区域与座位' },
  { to: '/admin/policies', label: '治理政策' },
  { to: '/admin/simulations', label: '政策模拟' },
  { to: '/admin/appeals', label: '申诉处理' },
  { to: '/admin/users', label: '用户管理' },
]

export default function AdminShell() {
  if (readSession()?.role !== 'ADMIN') return <ForbiddenPage />
  return <PageFrame title="管理端" links={links}><Outlet /></PageFrame>
}
