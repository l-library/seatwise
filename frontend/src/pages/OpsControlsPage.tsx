import { useEffect, useRef, useState, type FormEvent } from 'react'
import { Link } from 'react-router'
import { apiGet, apiPatch } from '../api/client'
import type { components } from '../api/schema'
import { authOptions, readSession } from '../auth/session'
import ForbiddenPage from './ForbiddenPage'
import PageFrame from './PageFrame'
import RequestError from './RequestError'
import { useQuery, useWrite } from './requestState'

type Flags = components['schemas']['Flags']
type Features = components['schemas']['FeatureFlags']
type Drift = components['schemas']['DriftReport']
const labels = { prediction: '预测', waitlist: '候补', oversell: '超额准入', llm: 'LLM（本轮占位）' }
const object = (value: unknown): value is Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value)
const finiteNumber = (value: unknown): value is number => typeof value === 'number' && Number.isFinite(value)
const integer = (value: unknown): value is number => finiteNumber(value) && Number.isInteger(value)
const nullableString = (value: unknown) => value === null || typeof value === 'string'
const nullableNumber = (value: unknown) => value === null || finiteNumber(value)
const nullableInteger = (value: unknown) => value === null || integer(value)
const oneOf = <T extends string>(values: readonly T[], value: unknown): value is T => typeof value === 'string' && (values as readonly string[]).includes(value)
const rollingStatuses = ['TRIGGERED', 'OK', 'INSUFFICIENT_DATA', 'MODEL_UNAVAILABLE', 'SOURCE_UNAVAILABLE'] as const
const shareStatuses = ['TRIGGERED', 'OK', 'INSUFFICIENT_DATA', 'SOURCE_UNAVAILABLE'] as const
const portStatuses = ['OK', 'TRIGGERED', 'UNAVAILABLE'] as const
const statusLabels: Record<string, string> = { TRIGGERED: '已触发', OK: '正常', INSUFFICIENT_DATA: '数据不足', MODEL_UNAVAILABLE: '模型不可用', SOURCE_UNAVAILABLE: '数据源不可用', UNAVAILABLE: '不可用' }
const triggerLabels: Record<string, string> = { ROLLING_MAE_EXCEEDED: '滚动 MAE 连续超阈', SHARE_SHIFT_EXCEEDED: '区域份额位移超阈', CALENDAR_PORT_UNAVAILABLE: '校历过期满 7 天未更新' }
const options = (signal: AbortSignal) => authOptions(AbortSignal.any([signal, AbortSignal.timeout(5_000)]))
function readFlags(value: unknown): Flags {
  if (!object(value) || typeof value.policy_version !== 'number' || !Number.isSafeInteger(value.policy_version) || value.policy_version < 1 || !(value.model_version === null || (typeof value.model_version === 'string' && value.model_version.trim())) ||
    !object(value.feature_flag) || !Object.keys(labels).every((key) => typeof (value.feature_flag as Record<string, unknown>)[key] === 'boolean')) throw new Error('开关响应不完整，无法安全修改。')
  return value as Flags
}
function readMaeDay(value: unknown) {
  return object(value) && typeof value.date === 'string' && (value.status === 'OBSERVED' || value.status === 'MISSING') && integer(value.observations) && nullableNumber(value.mae) && typeof value.exceeded === 'boolean'
}
function readRollingMae(value: unknown) {
  return object(value) && nullableString(value.model_version) && typeof value.family === 'string' && oneOf(rollingStatuses, value.status) &&
    typeof value.assumption_only === 'boolean' && typeof value.proxy_metric === 'boolean' && finiteNumber(value.threshold) &&
    nullableNumber(value.mae) && integer(value.days_observed) && integer(value.consecutive_exceeded_days) && nullableString(value.reason) &&
    Array.isArray(value.days) && value.days.every(readMaeDay)
}
function readShareItem(value: unknown) {
  return object(value) && typeof value.zone_id === 'string' && finiteNumber(value.recent_share) && finiteNumber(value.baseline_share) &&
    finiteNumber(value.shift_pp) && typeof value.exceeded === 'boolean'
}
function readShareShift(value: unknown) {
  return object(value) && typeof value.group_type === 'string' && oneOf(shareStatuses, value.status) && typeof value.proxy_metric === 'boolean' &&
    typeof value.window_from === 'string' && typeof value.window_to === 'string' && typeof value.baseline_from === 'string' && typeof value.baseline_to === 'string' &&
    finiteNumber(value.threshold_pp) && nullableNumber(value.max_shift_pp) && Array.isArray(value.items) && value.items.every(readShareItem) && nullableString(value.reason)
}
function readPortHealth(value: unknown) {
  return object(value) && typeof value.port === 'string' && oneOf(portStatuses, value.status) && typeof value.available === 'boolean' &&
    nullableString(value.as_of) && nullableString(value.valid_until) && nullableInteger(value.expired_days) && integer(value.threshold_days) &&
    typeof value.exceeded === 'boolean' && nullableString(value.reason)
}
function readDrift(value: unknown): Drift {
  if (!object(value) || typeof value.generated_at !== 'string' || !Array.isArray(value.rolling_mae) || !value.rolling_mae.every(readRollingMae) ||
    !Array.isArray(value.share_shift) || !value.share_shift.every(readShareShift) || !Array.isArray(value.port_health) || !value.port_health.every(readPortHealth) ||
    !Array.isArray(value.triggered) || !value.triggered.every((item) => typeof item === 'string')) throw new Error('漂移响应不完整或字段无效，不能推断服务健康。')
  return value as Drift
}
const loadFlags = async (signal: AbortSignal) => readFlags(await apiGet('/admin/flags', options(signal)))
const loadDrift = async (signal: AbortSignal) => readDrift(await apiGet('/admin/drift', options(signal)))
function RollingMaeDetails({ checks }: { checks: Drift['rolling_mae'] }) {
  if (!checks.length) return <p>未提供滚动 MAE 明细。</p>
  return <>{checks.map((check, index) => <div key={`${check.model_version ?? 'no-model'}-${index}`} className="space-y-1">
    <p>模型：{check.model_version ?? '未提供'} · {check.family} · {statusLabels[check.status]} · 阈值 {check.threshold} · {check.assumption_only ? '仅假设校准' : '已训练模型'}</p>
    <p>窗口 MAE：{check.mae === null ? '未提供' : check.mae} · 观测 {check.days_observed}/5 天 · 连续超阈 {check.consecutive_exceeded_days} 天</p>
    {check.proxy_metric && <p>实际值口径：预约聚合代理指标。</p>}
    {check.reason && <p>原因：{check.reason}</p>}
    {check.days.length > 0 && <ul className="list-inside list-disc text-xs">{check.days.map((day) => <li key={day.date}>{day.date}：{day.status === 'MISSING' ? '无观测' : `观测 ${day.observations} 条`}，MAE {day.mae === null ? '未提供' : day.mae}，{day.exceeded ? '超阈' : '未超阈'}</li>)}</ul>}
  </div>)}</>
}
function ShareShiftDetails({ checks }: { checks: Drift['share_shift'] }) {
  if (!checks.length) return <p>未提供份额位移明细。</p>
  return <>{checks.map((check, index) => <div key={`${check.group_type}-${index}`} className="space-y-1">
    <p>分组：{check.group_type === 'zone' ? '区域级' : check.group_type} · {statusLabels[check.status]} · 最近 {check.window_from} 至 {check.window_to}，对比 {check.baseline_from} 至 {check.baseline_to}</p>
    <p>最大位移：{check.max_shift_pp === null ? '未提供' : `${check.max_shift_pp} pp`} · 阈值 {check.threshold_pp} pp</p>
    {check.proxy_metric && <p>口径：区域预约份额的滚动代理指标。</p>}
    {check.reason && <p>原因：{check.reason}</p>}
    {check.items.length > 0 ? <ul className="list-inside list-disc text-xs">{check.items.map((item) => <li key={item.zone_id}>{item.zone_id}：最近 {(item.recent_share * 100).toFixed(1)}%，对比 {(item.baseline_share * 100).toFixed(1)}%，位移 {item.shift_pp} pp{item.exceeded ? '（超阈）' : ''}</li>)}</ul> : <p>未提供区域份额。</p>}
  </div>)}</>
}
function PortHealthDetails({ checks }: { checks: Drift['port_health'] }) {
  if (!checks.length) return <p>未提供端口健康明细。</p>
  return <>{checks.map((check, index) => <div key={`${check.port}-${index}`} className="space-y-1">
    <p>{check.port} · {statusLabels[check.status]} · {check.available ? '在有效期内' : '当前不可用'}</p>
    <p>as_of：{check.as_of ?? '未提供'} · valid_until：{check.valid_until ?? '未提供'} · 已过期：{check.expired_days === null ? '未提供' : `${check.expired_days} 天`}（阈值 {check.threshold_days} 天）</p>
    {check.reason && <p>原因：{check.reason}</p>}
  </div>)}</>
}
function FlagForm({ flags, updated, write }: { flags: Flags; updated: () => void; write: ReturnType<typeof useWrite> }) {
  const [features, setFeatures] = useState<Features>(flags.feature_flag)
  const [reason, setReason] = useState('')
  const [confirmed, setConfirmed] = useState(false)
  const [validation, setValidation] = useState('')
  const changed = (Object.keys(labels) as (keyof Features)[]).filter((key) => flags.feature_flag[key] !== features[key])
  const edit = () => { setValidation(''); write.edited() }
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!changed.length || !reason.trim() || !confirmed) return setValidation('请修改至少一个开关，填写理由并确认。')
    if ((!flags.feature_flag.oversell && features.oversell) || (!flags.feature_flag.llm && features.llm)) return setValidation('本轮不能开启超额准入或 LLM。')
    const result = await write.run(async (idempotencyKey, signal) => {
      const current = await loadFlags(signal)
      if (current.policy_version !== flags.policy_version || current.model_version !== flags.model_version ||
        (Object.keys(labels) as (keyof Features)[]).some((key) => current.feature_flag[key] !== flags.feature_flag[key])) throw new Error('开关已被其他操作修改，请刷新后重新核对，未发送更新。')
      const response = readFlags(await apiPatch('/admin/flags', { feature_flag: features, reason: reason.trim() }, { ...options(signal), idempotencyKey }))
      if (response.policy_version !== flags.policy_version || response.model_version !== flags.model_version ||
        (Object.keys(labels) as (keyof Features)[]).some((key) => response.feature_flag[key] !== features[key])) throw new Error('服务端未确认目标开关，请刷新核对，不视为修改成功。')
      return response
    })
    if (result) updated()
  }
  return <form className="space-y-4" onSubmit={submit}>
    <fieldset className="space-y-3" disabled={write.pending}>
      <legend className="font-semibold text-heading">功能开关</legend>
      <p>政策指针：版本 {flags.policy_version} · 模型指针：{flags.model_version ?? '关闭／未配置'}</p>
      <p className="text-sm">政策回滚由管理员在治理政策页确认；<Link className="sw-link" to="/ops">模型按族切换或回滚</Link>，不通过此表单修改指针。</p>
      {(Object.keys(labels) as (keyof Features)[]).map((key) => <label className="flex items-start gap-2" key={key}>
        <input className="mt-1.5" type="checkbox" checked={features[key]} disabled={(key === 'oversell' || key === 'llm') && !flags.feature_flag[key]}
          onChange={(event) => { setFeatures((previous) => ({ ...previous, [key]: event.target.checked })); edit() }} />
        <span>{labels[key]}：{features[key] ? '开启' : '关闭'}</span>
      </label>)}
      <p className="text-sm">G4 标定尚未通过，禁止开启超额准入；若服务端原为开启可关闭。L1 本轮不实现，LLM 只允许关闭。预测关闭后应退回规则版，真实效果须联调验证。</p>
      <label className="sw-field">开关修改理由<input required value={reason} onChange={(event) => { setReason(event.target.value); edit() }} /></label>
      <ul className="list-inside list-disc" aria-label="待提交变更">{changed.map((key) => <li key={key}>{labels[key]}：{flags.feature_flag[key] ? '开启' : '关闭'} → {features[key] ? '开启' : '关闭'}</li>)}</ul>
      <label className="flex items-start gap-2"><input className="mt-1.5" type="checkbox" required checked={confirmed} onChange={(event) => { setConfirmed(event.target.checked); edit() }} />我已核对变更及降级影响，确认修改</label>
      <button className="sw-primary" disabled={!changed.length}>{write.pending ? '提交中…' : '确认修改开关'}</button>
    </fieldset>
    {validation && <p className="sw-error" role="alert">{validation}</p>}
    <RequestError error={write.error} />
  </form>
}
function Controls() {
  const noticeRef = useRef<HTMLParagraphElement>(null)
  const [revision, setRevision] = useState(0)
  const [notice, setNotice] = useState('')
  const write = useWrite()
  useEffect(() => { if (notice) noticeRef.current?.focus() }, [notice])
  const flags = useQuery(loadFlags, revision)
  const drift = useQuery(loadDrift, revision)
  const reload = () => { write.edited(); setNotice(''); setRevision((value) => value + 1) }
  return <section className="space-y-4">
    <h2 className="sw-title">开关与漂移告警</h2>
    <p>开关修改由服务端校验并持久化；漂移告警由服务端只读聚合计算，前端不自行推算或自动回滚。读取失败不代表开关关闭，也不代表无告警。</p>
    <button type="button" className="sw-button" disabled={flags.loading || drift.loading || write.pending} onClick={reload}>刷新运维状态</button>
    {notice && <p ref={noticeRef} tabIndex={-1} role="status">{notice}</p>}
    <section className="sw-card" aria-labelledby="flags-title">
      <h3 id="flags-title" className="font-semibold text-heading">当前开关</h3>
      {flags.loading ? <p role="status">正在读取开关…</p> : 'error' in flags ? <RequestError error={flags.error} retry={reload} /> : <FlagForm key={revision} flags={flags.data} write={write} updated={() => {
        setNotice('服务端已确认目标开关，正在重新读取。请在 1 分钟内核对规则版主流程。'); setRevision((value) => value + 1)
      }} />}
    </section>
    <section className="sw-card" aria-labelledby="drift-title">
      <h3 id="drift-title" className="font-semibold text-heading">漂移与端口健康</h3>
      <p className="text-sm">滚动 MAE 连续 5 天超阈、区域份额位移、校历过期满 7 天未更新等告警由服务端判定；份额当前仅到区域级代理指标，不含楼层或用户群体拆分，前端不推算或自动回滚。</p>
      {drift.loading ? <p role="status">正在读取漂移报告…</p> : 'error' in drift ? <RequestError error={drift.error} retry={write.pending ? undefined : reload} /> : <>
        <p className="text-xs sw-muted">报告生成时间：{drift.data.generated_at}</p>
        <h4 className="font-semibold">服务端触发项</h4>
        {drift.data.triggered.length ? <ul className="list-inside list-disc">{drift.data.triggered.map((item) => <li key={item}>告警：{triggerLabels[item] ?? item}（{item}）</li>)}</ul> : <p>服务端本次未报告触发项；不代表所有端口健康。</p>}
        <details>
          <summary className="sw-link py-2">滚动 MAE 详情</summary>
          <RollingMaeDetails checks={drift.data.rolling_mae} />
        </details>
        <details>
          <summary className="sw-link py-2">区域份额位移（代理指标）详情</summary>
          <ShareShiftDetails checks={drift.data.share_shift} />
        </details>
        <details>
          <summary className="sw-link py-2">端口健康详情</summary>
          <PortHealthDetails checks={drift.data.port_health} />
        </details>
      </>}
    </section>
  </section>
}
export default function OpsControlsPage() {
  if (readSession()?.role !== 'OPERATOR') return <ForbiddenPage />
  return <PageFrame title="运维端" links={[{ to: '/ops', label: '模型运维' }, { to: '/ops/controls', label: '开关与告警' }]}><Controls /></PageFrame>
}
