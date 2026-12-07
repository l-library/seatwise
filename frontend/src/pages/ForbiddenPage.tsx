import { Link } from 'react-router'

export default function ForbiddenPage() {
  return (
    <main className="grid min-h-svh place-items-center bg-canvas px-4 py-8 text-content">
      <div className="sw-card w-full max-w-lg">
        <h1 className="text-2xl font-medium text-heading">403</h1>
        <p className="mt-2 max-w-96">当前角色无权访问该区域。</p>
        <nav className="mt-6">
          <Link className="sw-link" to="/login">
            回登录页
          </Link>
        </nav>
      </div>
    </main>
  )
}
