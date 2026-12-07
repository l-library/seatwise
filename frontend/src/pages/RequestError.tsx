import { Link } from 'react-router'
import { ApiError } from '../api/client'

export default function RequestError({ error, retry }: { error: unknown; retry?: () => void }) {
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
      <p className="font-semibold">{api?.title ?? '请求未完成'}。{next}</p>
      <details className="mt-2">
        <summary>查看{api?.status === 409 || api?.status === 403 ? '拒绝' : '失败'}原因</summary>
        <p>{api?.detail || (error instanceof Error ? error.message : '没有收到更多错误信息。')}</p>
        {api && <p>HTTP {api.status}{api.code ? ` · ${api.code}` : ''}</p>}
        {problem?.errors?.map(({ field, message }, index) => <p key={index}>{field}：{message}</p>)}
        {problem?.violations?.map(({ code, message }, index) => <p key={index}>{message}（{code}）</p>)}
        {problem?.current_state && <p>当前状态：{problem.current_state}</p>}
        {problem?.appeal_id && <p>已有工单：{problem.appeal_id}</p>}
        {problem?.retry_after_seconds !== undefined && <p>请在 {problem.retry_after_seconds} 秒后重试。</p>}
        {api?.trace_id && <p>追踪编号：{api.trace_id}</p>}
      </details>
      {api?.status === 401 ? <Link className="sw-link" to="/login">重新登录</Link>
        : retry && <button type="button" className="sw-button mt-2" onClick={retry}>重试</button>}
    </div>
  )
}
