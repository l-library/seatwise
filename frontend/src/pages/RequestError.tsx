import { Link, useLocation } from 'react-router'
import { ApiError } from '../api/client'
import { useSession } from '../auth/session'
import { appealLabel } from './appealLabels'

const studentMessages: Record<string, string> = {
  VALIDATION_FAILED: '提交的信息不完整或格式不正确，请核对后重试。',
  POLICY_PARAM_OUT_OF_RANGE: '规则参数超出允许范围，请调整后重试。',
  CONFIRMATION_REQUIRED: '该操作需要确认后才能继续。',
  FORBIDDEN: '当前账号没有此操作的权限。',
  NOT_FOUND: '没有找到对应的记录，请刷新后重试。',
  SEAT_TAKEN: '该座位已被占用，请选择备选座位或重新选座。',
  WAITLIST_ALREADY_JOINED: '你已在该候补队列中，请等待结果。',
  WAITLIST_FULL: '候补队列已满，请选择其他时段。',
  BOOKING_STATE_CONFLICT: '预约状态已变化，请核对当前状态后再操作。',
  IDEMPOTENCY_RESULT_UNAVAILABLE: '暂时无法确认原操作结果。',
  RULE_VIOLATION: '该操作不符合当前预约规则，请核对后重试。',
  SEAT_CODE_INVALID: '座位码不正确，请核对现场座位码后重新输入。',
  QR_TOKEN_EXPIRED: '二维码已过期，请扫描设备刷新后的二维码。',
  QR_TOKEN_INVALID: '二维码无效，请重新扫描设备上的二维码。',
  QR_TOKEN_ZONE_MISMATCH: '该二维码不属于当前预约区域，请前往对应区域扫码。',
  APPEAL_ALREADY_OPEN: '该记录已有进行中的申诉，请在申诉记录中查看进展。',
  SIMULATION_RUNNING: '已有模拟正在运行，请稍后再试。',
  ACCOUNT_LOCKED: '账号已被锁定，请联系管理员。',
  RATE_LIMITED: '操作太频繁，请稍后重试。',
  INTERNAL: '服务暂时不可用，请稍后重试。',
  SERVICE_UNAVAILABLE: '服务暂时不可用，请稍后重试。',
  CHECK_IN_TOO_EARLY: '还没到签到时间，请在预约开始时再签到。',
}

const violationMessages: Record<string, string> = {
  ZONE_CLOSED: '所选时间不在区域开放时间内，请换时段或区域。',
  SLOT_EXPIRED: '该时段已经开始，请选择即将开始的时段。',
  CREDIT_TOO_LOW: '当前信用分低于预约门槛，暂时无法预约。',
  DURATION_EXCEEDED: '预约时长超过单次上限，请缩短时长。',
  DAILY_LIMIT_EXCEEDED: '已达当日预约时长上限，请改天再约或缩短时长。',
  ACTIVE_BOOKING_EXISTS: '你已有进行中的预约，请先处理该预约。',
  QUOTA_FULL: '该时段名额已满，请选择其他时段或加入候补。',
  SEAT_NOT_AVAILABLE: '该座位当前不可预约，请选择其他座位。',
  FEATURE_DISABLED: '该功能当前未开放。',
}

export default function RequestError({ error, retry }: { error: unknown; retry?: () => void }) {
  const role = useSession()?.role
  const location = useLocation()
  if (error === undefined) return null
  const api = error instanceof ApiError ? error : undefined
  const problem = api?.problem
  const resultUnavailable = api?.code === 'IDEMPOTENCY_RESULT_UNAVAILABLE'
  const next = api?.status === 401 ? '请重新登录。' : api?.status === 403 ? '请检查账号权限。'
    : api?.code === 'SEAT_TAKEN' ? '请选择备选时段或重新选座。'
    : api?.code === 'SEAT_CODE_INVALID' ? '请核对现场座位码后重新输入。'
    : api?.code === 'QR_TOKEN_EXPIRED' ? '请扫描设备刷新后的二维码。'
    : api?.code === 'QR_TOKEN_INVALID' ? '请重新扫描设备上的二维码。'
    : api?.code === 'QR_TOKEN_ZONE_MISMATCH' ? '请前往预约区域对应的签到设备扫码。'
    : api?.status === 409 ? '请核对当前状态和规则后再操作。'
    : api && api.status < 500 ? '请核对信息后重试。' : '请稍后重试。'
  const staff = role === 'ADMIN' || role === 'OPERATOR'
  const localMessage = staff && !api && error instanceof Error && /^[\u3400-\u9fff]/.test(error.message) ? error.message : undefined
  const onLogin = location.pathname.replace(/\/+$/, '') === '/login'
  const studentViolation = !staff && api?.code === 'RULE_VIOLATION'
    ? [...new Set(problem?.violations?.map(({ code }) => violationMessages[code as string]).filter((text): text is string => Boolean(text)))].join('')
    : ''
  const studentFallback = !api ? '请求未完成，请重试。'
    : api.status === 429 ? '操作太频繁，请稍后重试。'
    : api.status >= 500 ? '服务暂时不可用，请稍后重试。'
    : `请求未完成。${next}`
  const studentMessage = api?.code === 'UNAUTHENTICATED'
    ? onLogin ? '账号或密码不正确，请重新输入。' : '登录状态已失效，请重新登录。'
    : studentMessages[api?.code ?? '']
  const message = staff
    ? api?.detail || localMessage || (resultUnavailable ? '暂时无法确认原操作结果。' : `${api?.title ?? '请求未完成'}。${next}`)
    : studentViolation || studentMessage || studentFallback
  return (
    <div className="sw-error" role="alert">
      <p className="font-semibold">{message}</p>
      {resultUnavailable && <p>请查看对应记录确认操作结果，或联系管理员协助查询。</p>}
      {staff && problem?.errors?.map(({ field, message }, index) => <p key={index}>{field ? `${field}：${message}` : message}</p>)}
      {staff && problem?.violations?.map(({ message }, index) => <p key={index}>{message}</p>)}
      {!resultUnavailable && problem?.retry_after_seconds !== undefined && <p>请在 {problem.retry_after_seconds} 秒后重试。</p>}
      {role === 'ADMIN' && api?.trace_id && <p>错误编号：{api.trace_id}（如需排查可发给运维）</p>}
      {role === 'OPERATOR' && !localMessage && <details className="mt-2">
        <summary>技术信息</summary>
        {api && <p className="flex flex-wrap gap-x-3"><span>HTTP {api.status}</span>{api.code && <span>错误码：{api.code}</span>}</p>}
        {!api && error instanceof Error && <p>{error.message}</p>}
        {problem?.current_state && <p>当前状态：{problem.current_state}</p>}
        {problem?.appeal_id && <p>已有申诉：{appealLabel(problem.appeal_id)}</p>}
        {api?.trace_id && <p>追踪编号：{api.trace_id}</p>}
      </details>}
      {api?.status === 401
        ? !onLogin && <Link className="sw-link" to="/login">重新登录</Link>
        : !resultUnavailable && retry && <button type="button" className="sw-button mt-2" onClick={retry}>重试</button>}
    </div>
  )
}
