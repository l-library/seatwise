import { Armchair, Eye, EyeOff, FlaskConical, IdCard, LockKeyhole, LogIn } from 'lucide-react'
import { useState, type FormEvent } from 'react'
import { useLocation, useNavigate } from 'react-router'
import { apiPost } from '../api/client'
import { demoEnabled } from '../api/demo'
import { consumeLoginReturn, readLoginNotice, writeSession } from '../auth/session'
import Brand from './Brand'
import RequestError from './RequestError'
import { useWrite } from './requestState'

export default function LoginPage() {
  const navigate = useNavigate()
  const location = useLocation()
  const login = useWrite()
  const [expired] = useState(() => readLoginNotice().expired)
  const [validation, setValidation] = useState('')
  const [showPassword, setShowPassword] = useState(false)

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const data = new FormData(event.currentTarget)
    const username = data.get('username')
    const password = data.get('password')
    if (typeof username !== 'string' || !username.trim() || typeof password !== 'string' || !password) return setValidation('请输入账号和密码。')
    const path = await login.run(async (_, signal) => {
      const session = await apiPost('/auth/login', { username: username.trim(), password }, { signal })
      signal.throwIfAborted()
      writeSession(session)
      return consumeLoginReturn(session.role, location.state?.returnTo)
    })
    if (path) navigate(path, { replace: true })
  }

  return (
    <main className="sw-login">
      <div className="sw-login-card">
        <div className="sw-login-hero">
          <Brand />
          <div className="sw-hero-seats" aria-hidden="true">
            {Array.from({ length: 25 }, (_, index) => <Armchair key={index} />)}
          </div>
          <p className="hidden font-mono text-xs tracking-widest text-white/80 lg:block">campus / seatwise</p>
          <Armchair aria-hidden="true" className="size-6 text-white/70 lg:hidden" />
        </div>
        <div className="flex items-center justify-center px-6 py-14 sm:px-12 lg:py-16">
          <div className="w-full max-w-100 space-y-6">
            <h1 className="flex items-center gap-3 text-2xl font-bold text-heading"><LogIn aria-hidden="true" className="text-blue-400" />登录</h1>
            <p>校园图书馆座位预约、现场签到与信用管理平台。</p>
            {expired && <p className="sw-error" role="status">登录状态已失效，请重新登录。</p>}
            {demoEnabled() && <div className="sw-demo items-start" role="status">
              <FlaskConical aria-hidden="true" size={16} className="mt-0.5 shrink-0" />
              <div className="space-y-1">
                <p>演示/mock，未真实联调</p>
                <p>演示账号：<code>student</code>（学生）、<code>admin</code>（管理员）或 <code>operator</code>（运维），密码均为 <code>demo</code>。请勿输入真实凭据。</p>
              </div>
            </div>}
            <form className="space-y-4" onSubmit={submit} onChange={() => { login.edited(); setValidation('') }}>
              <fieldset className="space-y-5" disabled={login.pending}>
                <label className="sw-field">账号<span className="sw-input-wrap">
                  <IdCard aria-hidden="true" /><input name="username" placeholder="请输入账号" autoComplete="username" required />
                </span></label>
                <div className="sw-field">
                  <label htmlFor="login-password">密码</label>
                  <div className="sw-input-wrap">
                    <LockKeyhole aria-hidden="true" />
                    <input id="login-password" name="password" type={showPassword ? 'text' : 'password'} placeholder="请输入密码" autoComplete="current-password" required />
                    <button type="button" className="absolute inset-y-0 right-0 flex w-11 items-center justify-center rounded-lg" aria-label={showPassword ? '隐藏密码' : '显示密码'} aria-pressed={showPassword} aria-controls="login-password" onClick={() => setShowPassword((value) => !value)}>
                      {showPassword ? <EyeOff aria-hidden="true" size={18} /> : <Eye aria-hidden="true" size={18} />}
                    </button>
                  </div>
                </div>
                <button type="submit" className="sw-primary mt-1 min-h-12 w-full">{login.pending ? '登录中…' : '登录'}</button>
              </fieldset>
              {validation && <p className="sw-error" role="alert">{validation}</p>}
              <RequestError error={login.error} />
            </form>
          </div>
        </div>
      </div>
    </main>
  )
}
