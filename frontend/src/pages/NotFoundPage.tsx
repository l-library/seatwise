import { Link } from 'react-router'
import { roleHome, useSession } from '../auth/session'

export default function NotFoundPage() {
  const session = useSession()
  return (
    <main className="grid min-h-svh place-items-center bg-canvas px-4 py-8 text-content">
      <div className="sw-card w-full max-w-lg">
        <h1 className="text-2xl font-medium text-heading">找不到该页面</h1>
        <p className="mt-2 max-w-96">你访问的地址不存在或已移动。</p>
        <nav className="mt-6">
          <Link className="sw-link" to={session ? roleHome(session.role) : '/login'}>
            {session ? '返回首页' : '返回登录页'}
          </Link>
        </nav>
      </div>
    </main>
  )
}
