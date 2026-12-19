import { useCallback, useState, type FormEvent } from 'react'
import { apiGet, apiPatch, apiPost } from '../../api/client'
import type { components } from '../../api/schema'
import { authOptions, readSession } from '../../auth/session'
import Pagination from '../Pagination'
import RequestError from '../RequestError'
import { useQuery, useWrite } from '../requestState'

type User = components['schemas']['ManagedUser']
const roles = { STUDENT: '学生', ADMIN: '管理员', OPERATOR: '运维' }
const size = 20

function UserForm({ user, saved, cancel }: { user?: User; saved: (message: string) => void; cancel: () => void }) {
  const write = useWrite()
  const [validation, setValidation] = useState('')
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const data = new FormData(event.currentTarget)
    const username = String(data.get('username') ?? '').trim()
    const display_name = String(data.get('display_name') ?? '').trim()
    const password = String(data.get('password') ?? '')
    const reason = String(data.get('reason') ?? '').trim()
    if (user ? !reason || reason.length > 500 : !/^[A-Za-z0-9_.-]{1,64}$/.test(username)
      || !display_name || display_name.length > 100 || !password.trim() || password.length < 12 || password.length > 200) {
      return setValidation(user ? '请输入 1–500 字符的操作理由。' : '请填写有效账号、展示名及 12–200 字符的初始密码。')
    }
    const result = await write.run((idempotencyKey, signal) => user
      ? apiPatch('/admin/users/{user_id}', { enabled: !user.enabled, reason }, {
        ...authOptions(signal), idempotencyKey, pathParams: { user_id: user.id },
      })
      : apiPost('/admin/users', { username, display_name, password }, { ...authOptions(signal), idempotencyKey }))
    if (result) saved(user ? `${result.username} 已${result.enabled ? '启用' : '停用'}。` : `学生账号 ${result.username} 已创建。`)
  }
  return <form className="sw-card" onSubmit={submit} onChange={() => { write.edited(); setValidation('') }}>
    <h3 className="font-semibold text-heading">{user ? `${user.enabled ? '停用' : '启用'}账号：${user.username}` : '创建学生账号'}</h3>
    <fieldset className="grid gap-3 sm:grid-cols-2" disabled={write.pending}>
      {user ? <>
        <p className="sw-muted sm:col-span-2">{user.enabled ? '停用后所有登录会话立即失效，预约、候补和信用记录保留。' : '启用后可重新登录，旧会话不会恢复。'}</p>
        <label className="sw-field sm:col-span-2">操作理由<input name="reason" required maxLength={500} /></label>
      </> : <>
        <label className="sw-field">账号<input name="username" autoComplete="off" required maxLength={64} pattern="[A-Za-z0-9_.\-]+" aria-describedby="username-hint" /></label>
        <label className="sw-field">展示名<input name="display_name" required maxLength={100} /></label>
        <p className="sw-muted text-sm sm:col-span-2" id="username-hint">账号可含字母、数字、点、下划线和连字符，大小写不敏感。</p>
        <label className="sw-field sm:col-span-2">初始密码<input name="password" type="password" autoComplete="new-password" required minLength={12} maxLength={200} /></label>
      </>}
      <div className="flex gap-2 sm:col-span-2">
        <button className="sw-primary">{write.pending ? '保存中…' : user ? `确认${user.enabled ? '停用' : '启用'}` : '创建学生账号'}</button>
        <button className="sw-button" type="button" onClick={cancel}>取消</button>
      </div>
    </fieldset>
    {validation && <p role="alert" className="sw-error">{validation}</p>}
    <RequestError error={write.error} />
  </form>
}

export default function UsersPage() {
  const [page, setPage] = useState(0)
  const [revision, setRevision] = useState(0)
  const [editing, setEditing] = useState<User | 'new'>()
  const [notice, setNotice] = useState('')
  const load = useCallback((signal: AbortSignal) => apiGet('/admin/users', {
    ...authOptions(signal), query: { page: String(page), size: String(size) },
  }), [page])
  const result = useQuery(load, revision)
  const self = readSession()?.user.id
  function saved(message: string) {
    setNotice(message)
    setEditing(undefined)
    setRevision((value) => value + 1)
  }
  return <section className="space-y-3">
    <h2 className="sw-title">用户管理</h2>
    {notice && <p role="status">{notice}</p>}
    <button className="sw-primary" type="button" disabled={Boolean(editing)} onClick={() => { setNotice(''); setEditing('new') }}>创建账号</button>
    {editing && <UserForm key={editing === 'new' ? 'new' : editing.id} user={editing === 'new' ? undefined : editing} saved={saved} cancel={() => setEditing(undefined)} />}
    {result.loading ? <p role="status">正在读取用户…</p> : 'error' in result
      ? <RequestError error={result.error} retry={() => setRevision((value) => value + 1)} /> : <>
        {!result.data.items.length && <p>暂无用户。</p>}
        <ul className="grid gap-3 sm:grid-cols-2">{result.data.items.map((user) => <li className="sw-card" key={user.id}>
          <h3 className="font-semibold text-heading">{user.display_name}</h3>
          <dl className="grid grid-cols-3 gap-2 text-sm">
            <div><dt className="sw-muted">账号</dt><dd className="break-all">{user.username}</dd></div>
            <div><dt className="sw-muted">角色</dt><dd>{roles[user.role]}</dd></div>
            <div><dt className="sw-muted">状态</dt><dd>{user.enabled ? '启用' : '停用'}</dd></div>
          </dl>
          <button className="sw-button w-fit" type="button" disabled={Boolean(editing) || (user.id === self && user.enabled)}
            onClick={() => { setNotice(''); setEditing(user) }}>{user.enabled ? '停用' : '启用'} {user.username}</button>
          {user.id === self && <p className="sw-muted text-sm">当前账号，不能停用自己。</p>}
        </li>)}</ul>
        <Pagination page={page} size={size} total={result.data.total} change={setPage} />
      </>}
  </section>
}
