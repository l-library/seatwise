import { useState, type FormEvent } from 'react'
import { useNavigate } from 'react-router'
import { apiPost } from '../api/client'
import { demoEnabled } from '../api/demo'
import { writeSession } from '../auth/session'
import DemoBanner from './DemoBanner'
import RequestError from './RequestError'
import { useWrite } from './requestState'

export default function LoginPage() {
  const navigate = useNavigate()
  const login = useWrite()
  const [validation, setValidation] = useState('')

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const data = new FormData(event.currentTarget)
    const username = data.get('username')
    const password = data.get('password')
    if (typeof username !== 'string' || !username.trim() || typeof password !== 'string' || !password) return setValidation('请输入账号和密码。')
    const path = await login.run(async (_, signal) => {
      const session = await apiPost('/auth/login', { username: username.trim(), password }, { signal })
      signal.throwIfAborted()
      return writeSession(session)
    })
    if (path) navigate(path, { replace: true })
  }

  return (
    <main className="mx-auto max-w-md space-y-4 px-4 py-10">
      <DemoBanner />
      <h1 className="text-2xl font-semibold text-heading">登录 Seatwise</h1>
      {demoEnabled() && <p>演示账号：<code>student</code>（学生）或 <code>admin</code>（管理员），密码均为 <code>demo</code>。请勿输入真实凭据。</p>}
      <form className="sw-card" onSubmit={submit} onChange={() => { login.edited(); setValidation('') }}>
        <fieldset className="space-y-3" disabled={login.pending}>
          <label className="sw-field">账号<input name="username" autoComplete="username" required /></label>
          <label className="sw-field">密码<input name="password" type="password" autoComplete="current-password" required /></label>
          <button type="submit" className="sw-primary">{login.pending ? '登录中…' : '登录'}</button>
        </fieldset>
        {validation && <p className="sw-error" role="alert">{validation}</p>}
        <RequestError error={login.error} />
      </form>
    </main>
  )
}
