import type { ReactNode } from 'react'
import { NavLink } from 'react-router'
import { apiPost } from '../api/client'
import { authOptions, clearSession, readSession } from '../auth/session'
import DemoBanner from './DemoBanner'
import RequestError from './RequestError'
import { useWrite } from './requestState'

export default function PageFrame({ title, links = [], children }: {
  title: string
  links?: ReadonlyArray<{ to: string; label: string }>
  children: ReactNode
}) {
  const logout = useWrite()
  async function signOut() {
    const active = readSession()
    if (!active) return clearSession()
    const done = await logout.run(async (_, signal) => {
      await apiPost('/auth/logout', undefined, authOptions(signal))
      return true
    })
    if (done || Date.parse(active.expires_at) <= Date.now()) clearSession(active)
  }
  return (
    <main className="min-h-svh px-4 py-6 sm:py-9">
      <div className="mx-auto max-w-5xl space-y-5">
        <DemoBanner />
        <header className="flex flex-wrap items-center justify-between gap-3 border-b border-line pb-4">
          <div>
            <p className="text-sm font-semibold tracking-wide">Seatwise · 座位服务</p>
            <h1 className="text-2xl font-semibold text-heading">{title}</h1>
          </div>
          <div className="flex flex-wrap items-center gap-3">
            <span>{readSession()?.user.display_name}</span>
            <button type="button" className="sw-button" onClick={signOut} disabled={logout.pending}>退出登录</button>
          </div>
        </header>
        <RequestError error={logout.error} />
        {links.length > 0 && <nav aria-label="业务导航" className="flex flex-wrap gap-2">
          {links.map(({ to, label }) => <NavLink className="sw-nav" end key={to} to={to}>{label}</NavLink>)}
        </nav>}
        {children}
      </div>
    </main>
  )
}
