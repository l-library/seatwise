import { Link, useLocation } from 'react-router'
import { ApiError } from '../api/client'
import { useSession } from '../auth/session'

export default function RequestError({ error, retry }: { error: unknown; retry?: () => void }) {
  const role = useSession()?.role
  const location = useLocation()
  if (error === undefined) return null
  const api = error instanceof ApiError ? error : undefined
  const problem = api?.problem
  const next = api?.status === 401 ? '请重新登录。' : api?.status === 403 ? '请检查账号权限。'
    : api?.code === 'SEAT_TAKEN' ? '请选择备选时段或重新选座。'
    : api?.code === 'SEAT_CODE_INVALID' ? '请核对现场座位码后重新输入。'
    : api?.status === 409 ? '请核对当前状态和规则后再操作。'
    : api && api.status < 500 ? '请核对信息后重试。' : '请检查服务连接后重试。'
  return (
    <div className="sw-error" role="alert">
      <p className="font-semibold">{api?.detail || `${api?.title ?? '请求未完成'}。${next}`}</p>
      {problem?.errors?.map(({ field, message }, index) => <p key={index}>{role && role !== 'STUDENT' && field ? `${field}：${message}` : message}</p>)}
      {problem?.violations?.map(({ message }, index) => <p key={index}>{message}</p>)}
      {problem?.retry_after_seconds !== undefined && <p>请在 {problem.retry_after_seconds} 秒后重试。</p>}
      {role === 'ADMIN' && api?.trace_id && <p>错误编号：{api.trace_id}（如需排查可发给运维）</p>}
      {role === 'OPERATOR' && <details className="mt-2">
        <summary>技术信息</summary>
        {api && <p>HTTP {api.status}{api.code ? ` · ${api.code}` : ''}</p>}
        {!api && error instanceof Error && <p>{error.message}</p>}
        {problem?.current_state && <p>当前状态：{problem.current_state}</p>}
        {problem?.appeal_id && <p>已有工单：{problem.appeal_id}</p>}
        {api?.trace_id && <p>追踪编号：{api.trace_id}</p>}
      </details>}
      {api?.status === 401
        ? location.pathname !== '/login' && <Link className="sw-link" to="/login">重新登录</Link>
        : retry && <button type="button" className="sw-button mt-2" onClick={retry}>重试</button>}
    </div>
  )
}
