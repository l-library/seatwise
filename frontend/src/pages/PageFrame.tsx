import { CalendarDays, ChartNoAxesCombined, CircleHelp, Gavel, LayoutGrid, LogOut, Search, ShieldCheck, SlidersHorizontal, Users } from 'lucide-react'
import type { ReactNode } from 'react'
import { NavLink } from 'react-router'
import { apiPost } from '../api/client'
import { clearSession, readSession, useSession } from '../auth/session'
import Brand from './Brand'

const navIcons = {
  '/student': Search,
  '/student/bookings': CalendarDays,
  '/student/credit': ShieldCheck,
  '/admin': ChartNoAxesCombined,
  '/admin/facilities': LayoutGrid,
  '/admin/policies': SlidersHorizontal,
  '/admin/simulations': ChartNoAxesCombined,
  '/ops': SlidersHorizontal,
  '/ops/controls': ShieldCheck,
  '/admin/appeals': Gavel,
  '/admin/users': Users,
}

export default function PageFrame({ title, links = [], children }: {
  title: string
  links?: ReadonlyArray<{ to: string; label: string }>
  children: ReactNode
}) {
  const session = useSession()
  function signOut() {
    const active = readSession()
    if (active) {
      void apiPost('/auth/logout', undefined, { signal: AbortSignal.timeout(5_000), token: active.access_token })
        .catch(() => { /* Server logout is best effort; local access is revoked immediately. */ })
    }
    clearSession(active)
  }
  return (
    <div className="min-h-svh">
      <a className="sr-only z-20 rounded-lg bg-surface p-3 text-heading focus:not-sr-only focus:fixed focus:top-2 focus:left-2" href="#main-content">跳到主要内容</a>
      <header className="border-b border-line bg-surface">
        <div className="mx-auto flex max-w-360 flex-wrap items-center gap-x-3 px-3 sm:gap-x-6 sm:px-8">
          <div className="flex min-h-16 min-w-0 shrink items-center gap-2.5 text-heading sm:shrink-0 sm:gap-3">
            <Brand />
            <span aria-hidden="true" className="hidden h-5 w-px shrink-0 bg-line sm:inline-block" />
            <h1 className="truncate text-base font-semibold tracking-tight sm:text-lg">{title}</h1>
          </div>
          {links.length > 0 && <nav aria-label="业务导航" className="order-3 flex w-full gap-1 overflow-x-auto border-t border-line py-1 lg:order-none lg:w-auto lg:flex-1 lg:border-t-0 lg:py-0">
            {links.map(({ to, label }) => {
              const Icon = navIcons[to as keyof typeof navIcons] ?? CircleHelp
              return <NavLink className="sw-nav min-w-max flex-1 px-2 text-xs sm:flex-none sm:px-4 sm:text-sm" end key={to} to={to}><Icon aria-hidden="true" size={20} />{label}</NavLink>
            })}
          </nav>}
          <div className="ml-auto flex min-w-0 flex-1 items-center justify-end gap-2 text-sm lg:flex-none">
            <span className="hidden rounded-full bg-canvas px-3 py-0.5 text-xs sw-muted sm:inline">{session && { STUDENT: '学生', ADMIN: '管理员', OPERATOR: '运维' }[session.role]}</span>
            <span className="sr-only text-heading sm:not-sr-only sm:max-w-40 sm:truncate" title={session?.user.display_name}>{session?.user.display_name}</span>
            <span className="inline-flex size-8 items-center justify-center rounded-full bg-blue-100 font-semibold text-blue-800" aria-hidden="true">{session?.user.display_name.slice(0, 1)}</span>
            <button type="button" className="sw-nav px-2" aria-label="退出登录" title="退出登录" onClick={signOut}><LogOut aria-hidden="true" size={18} /></button>
          </div>
        </div>
      </header>
      <main id="main-content" tabIndex={-1} className="mx-auto max-w-288 space-y-4 px-3 py-4 sm:space-y-6 sm:px-4 sm:py-6">
        {children}
      </main>
    </div>
  )
}
