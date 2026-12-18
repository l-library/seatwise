import { useEffect, useRef, useState, type FormEvent } from 'react'
import { Link } from 'react-router'
import { apiGet, apiPatch } from '../api/client'
import type { components } from '../api/schema'
import { authOptions, readSession } from '../auth/session'
import ForbiddenPage from './ForbiddenPage'
import PageFrame from './PageFrame'
import RequestError from './RequestError'
import { useQuery, useWrite } from './requestState'
import { displayTime, displayDate } from './time'

type Flags = components['schemas']['Flags']
type Features = components['schemas']['FeatureFlags']
type Drift = components['schemas']['DriftReport']
const labels = { prediction: '预测', waitlist: '候补', oversell: '超额预约', llm: '自然语言找座' }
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
const triggerLabels: Record<string, string> = { ROLLING_MAE_EXCEEDED: '预测误差连续5天超标', SHARE_SHIFT_EXCEEDED: '区域使用分布变化较大', CALENDAR_PORT_UNAVAILABLE: '校历数据已过期7天' }
const options = (signal: AbortSignal) => authOptions(AbortSignal.any([signal, AbortSignal.timeout(5_000)]))
function readFlags(value: unknown): Flags {
  if (!object(value) || typeof value.policy_version !== 'number' || !Number.isSafeInteger(value.policy_version) || value.policy_version < 1 || !(value.model_version === null || (typeof value.model_version === 'string' && value.model_version.trim())) ||
    !object(value.feature_flag) || !Object.keys(labels).every((key) => typeof (value.feature_flag as Record<string, unknown>)[key] === 'boolean')) throw new Error('开关数据读取失败，请刷新。')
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
    !Array.isArray(value.triggered) || !value.triggered.every((item) => typeof item === 'string')) throw new Error('监测数据读取失败，请刷新。')
  return value as Drift
}
const loadFlags = async (signal: AbortSignal) => readFlags(await apiGet('/admin/flags', options(signal)))
const loadDrift = async (signal: AbortSignal) => readDrift(await apiGet('/admin/drift', options(signal)))
function RollingMaeDetails({ checks }: { checks: Drift['rolling_mae'] }) {
  return <>{checks.map((check, index) => <div key={index} className="space-y-1">
    <p>预测误差监测：{statusLabels[check.status]}</p>
    <p className="flex flex-wrap gap-x-3">
      <span>已收集 {check.days_observed}/5 天数据</span>
      <span>连续超标 {check.consecutive_exceeded_days} 天</span>
    </p>
    {check.mae !== null && <p>平均误差：{(check.mae * 100).toFixed(1)} 个百分点</p>}
    <p>告警阈值：{(check.threshold * 100).toFixed(1)} 个百分点</p>
  </div>)}</>
}
function ShareShiftDetails({ checks }: { checks: Drift['share_shift'] }) {
  return <>{checks.map((check, index) => <div key={index} className="space-y-1">
    <p>区域使用变化：{statusLabels[check.status]}</p>
    {check.max_shift_pp !== null && <p>最大变化：{check.max_shift_pp} 个百分点</p>}
    <p>告警阈值：{check.threshold_pp} 个百分点</p>
  </div>)}</>
}
function PortHealthDetails({ checks }: { checks: Drift['port_health'] }) {
  return <>{checks.map((check, index) => <div key={index} className="space-y-1">
    <p>校历数据：{statusLabels[check.status]}</p>
    {check.as_of && <p>更新于 {displayTime(check.as_of)}</p>}
    {check.valid_until && <p>有效至 {displayDate(check.valid_until)}</p>}
    {check.expired_days !== null && check.expired_days > 0 && <p>已过期 {check.expired_days} 天</p>}
  </div>)}</>
}
function FlagForm({ flags, updated, write }: { flags: Flags; updated: () => void; write: ReturnType<typeof useWrite> }) {
  const [features, setFeatures] = useState<Features>(flags.feature_flag)
  const [reason, setReason] = useState('')
  const [validation, setValidation] = useState('')
  const changed = (Object.keys(labels) as (keyof Features)[]).filter((key) => flags.feature_flag[key] !== features[key])
  const edit = () => { setValidation(''); write.edited() }
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!changed.length || !reason.trim()) return setValidation('请选择变更并填写理由。')
    if ((!flags.feature_flag.oversell && features.oversell) || (!flags.feature_flag.llm && features.llm)) return setValidation('此功能尚未开放，请选择其他变更。')
    const result = await write.run(async (idempotencyKey, signal) => {
      const current = await loadFlags(signal)
      if (current.policy_version !== flags.policy_version || current.model_version !== flags.model_version ||
        (Object.keys(labels) as (keyof Features)[]).some((key) => current.feature_flag[key] !== flags.feature_flag[key])) throw new Error('开关已更新，请刷新后重新选择。')
      const response = readFlags(await apiPatch('/admin/flags', { feature_flag: features, reason: reason.trim() }, { ...options(signal), idempotencyKey }))
      if (response.policy_version !== flags.policy_version || response.model_version !== flags.model_version ||
        (Object.keys(labels) as (keyof Features)[]).some((key) => response.feature_flag[key] !== features[key])) throw new Error('开关保存结果与所选状态不一致，请刷新。')
      return response
    })
    if (result) updated()
  }
  return <form className="space-y-4" onSubmit={submit}>
    <fieldset className="space-y-3" disabled={write.pending}>
      <legend className="font-semibold text-heading">功能开关</legend>
      <div className="grid gap-3 sm:grid-cols-2">{(['prediction', 'waitlist'] as const).map((key) => <div className="rounded-lg border border-line p-3" key={key}>
        <p className="mb-2 flex items-center justify-between font-medium">{labels[key]}<span className="sw-badge">{flags.feature_flag[key] ? '已开启' : '已关闭'}</span></p>
        <label className="flex items-center gap-2"><input type="checkbox" checked={features[key]} onChange={(event) => { setFeatures((previous) => ({ ...previous, [key]: event.target.checked })); edit() }} />启用{labels[key]}</label>
      </div>)}</div>
      <div className="space-y-1">
        <p className="flex flex-wrap items-center gap-2 font-medium text-heading">超额预约<span className="sw-badge">{flags.feature_flag.oversell ? '已开启' : '未启用'}</span></p>
        {!flags.feature_flag.oversell && <p className="sw-muted text-xs">完成超额预约安全验证后可用</p>}
      </div>
      {(['oversell', 'llm'] as const).filter((key) => flags.feature_flag[key]).map((key) => <label className="flex gap-2" key={key}>
        <input type="checkbox" checked={features[key]} onChange={(event) => { setFeatures((previous) => ({ ...previous, [key]: event.target.checked })); edit() }} />启用{labels[key]}
      </label>)}
      <Link className="sw-link" to="/ops">管理模型版本</Link>
      <label className="sw-field">开关修改理由<input required value={reason} onChange={(event) => { setReason(event.target.value); edit() }} /></label>
      <ul className="list-inside list-disc" aria-label="待提交变更">{changed.map((key) => <li key={key}>{labels[key]}：{flags.feature_flag[key] ? '开启' : '关闭'} → {features[key] ? '开启' : '关闭'}</li>)}</ul>
      <button className="sw-primary" disabled={!changed.length}>{write.pending ? '提交中…' : '保存开关变更'}</button>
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
    <h2 className="sw-title">运行状态</h2>
    <button type="button" className="sw-button" disabled={flags.loading || drift.loading || write.pending} onClick={reload}>刷新运维状态</button>
    {notice && <p ref={noticeRef} tabIndex={-1} role="status">{notice}</p>}
    <section className="sw-card" aria-labelledby="flags-title">
      <h3 id="flags-title" className="font-semibold text-heading">当前开关</h3>
      {flags.loading ? <p role="status">正在读取开关…</p> : 'error' in flags ? <RequestError error={flags.error} retry={reload} /> : <FlagForm key={revision} flags={flags.data} write={write} updated={() => {
        setNotice('开关已保存。'); setRevision((value) => value + 1)
      }} />}
    </section>
    <section className="sw-card" aria-labelledby="drift-title">
      <h3 id="drift-title" className="font-semibold text-heading">运行监测</h3>
      {drift.loading ? <p role="status">正在读取漂移报告…</p> : 'error' in drift ? <RequestError error={drift.error} retry={write.pending ? undefined : reload} /> : <>
        <p className="text-xs sw-muted">报告生成时间：{displayTime(drift.data.generated_at)}</p>
        <h4 className="font-semibold">当前告警</h4>
        {drift.data.triggered.length ? <ul className="list-inside list-disc">{drift.data.triggered.map((item) => <li key={item}>告警：{triggerLabels[item] ?? '运行监测异常'}</li>)}</ul> : <p>暂无已触发告警。</p>}
        <div className="grid gap-3 lg:grid-cols-3">
          <div className="rounded-xl border border-line bg-code p-3">
            <RollingMaeDetails checks={drift.data.rolling_mae} />
          </div>
          <div className="rounded-xl border border-line bg-code p-3">
            <ShareShiftDetails checks={drift.data.share_shift} />
          </div>
          <div className="rounded-xl border border-line bg-code p-3">
            <PortHealthDetails checks={drift.data.port_health} />
          </div>
        </div>
      </>}
    </section>
  </section>
}
export default function OpsControlsPage() {
  if (readSession()?.role !== 'OPERATOR') return <ForbiddenPage />
  return <PageFrame title="运维端" links={[{ to: '/ops', label: '模型运维' }, { to: '/ops/controls', label: '开关与告警' }]}><Controls /></PageFrame>
}
