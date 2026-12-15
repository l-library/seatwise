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
const labels = { prediction: '预测', waitlist: '候补', oversell: '超额准入', llm: 'LLM（本轮占位）' }
const object = (value: unknown): value is Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value)
const options = (signal: AbortSignal) => authOptions(AbortSignal.any([signal, AbortSignal.timeout(5_000)]))
function readFlags(value: unknown): Flags {
  if (!object(value) || typeof value.policy_version !== 'number' || !Number.isSafeInteger(value.policy_version) || value.policy_version < 1 || !(value.model_version === null || (typeof value.model_version === 'string' && value.model_version.trim())) ||
    !object(value.feature_flag) || !Object.keys(labels).every((key) => typeof (value.feature_flag as Record<string, unknown>)[key] === 'boolean')) throw new Error('开关响应不完整，无法安全修改。')
  return value as Flags
}
const loadFlags = async (signal: AbortSignal) => readFlags(await apiGet('/admin/flags', options(signal)))
async function loadDrift(signal: AbortSignal) {
  const value = await apiGet('/admin/drift', options(signal))
  if (!object(value) || !Object.keys(value).length || (value.triggered !== undefined && (!Array.isArray(value.triggered) || !value.triggered.every((item) => typeof item === 'string'))) ||
    !(['rolling_mae', 'share_shift', 'port_health'] as const).every((key) => value[key] === undefined || (Array.isArray(value[key]) && value[key].every(object)))) throw new Error('漂移响应无效，不能推断服务健康。')
  return value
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
    <p>接口尚待真实联调。读取失败不代表开关关闭，也不代表无告警；不会自动回退到演示数据。</p>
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
      <p className="text-sm">滚动 MAE 连续 5 天超阈、楼层份额位移、校历端口失联 7 天等告警由服务端判定；前端不自行推算或自动回滚。</p>
      {drift.loading ? <p role="status">正在读取漂移报告…</p> : 'error' in drift ? <RequestError error={drift.error} retry={write.pending ? undefined : reload} /> : <>
        <h4 className="font-semibold">服务端触发项</h4>
        {drift.data.triggered === undefined ? <p>未返回触发状态，健康未知。</p> : drift.data.triggered.length ? <ul className="list-inside list-disc">{drift.data.triggered.map((item, index) => <li key={index}>告警：{item}</li>)}</ul> : <p>服务端本次未报告触发项；不代表所有端口健康。</p>}
        {(['rolling_mae', 'share_shift', 'port_health'] as const).map((key) => <details key={key}>
          <summary className="sw-link py-2">{{ rolling_mae: '滚动 MAE', share_shift: '楼层份额位移', port_health: '端口健康' }[key]}详情</summary>
          <p className="text-xs sw-muted">明细字段尚未在契约中结构化，按服务端原文展示，不补默认数值。</p>
          <pre className="whitespace-pre-wrap break-all rounded-lg bg-code p-3 text-xs">{drift.data[key]?.length ? JSON.stringify(drift.data[key], null, 2) : '未提供明细'}</pre>
        </details>)}
      </>}
    </section>
  </section>
}
export default function OpsControlsPage() {
  if (readSession()?.role !== 'OPERATOR') return <ForbiddenPage />
  return <PageFrame title="运维端" links={[{ to: '/ops', label: '模型运维' }, { to: '/ops/controls', label: '开关与告警' }]}><Controls /></PageFrame>
}
