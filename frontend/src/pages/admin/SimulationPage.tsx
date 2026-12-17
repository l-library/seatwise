import { useEffect, useRef, useState, type FormEvent } from 'react'
import { Link } from 'react-router'
import { apiGet, apiPost } from '../../api/client'
import type { components } from '../../api/schema'
import { authOptions } from '../../auth/session'
import RequestError from '../RequestError'
import { useQuery, useWrite } from '../requestState'
import { shiftDate, shanghaiToday } from '../time'

type Schema = components['schemas']
type Task = { accepted: Schema['SimulationAccepted']; request: Schema['SimulationCreateRequest']; version: number; grace: number }
const metrics = { effective_utilization: '有效利用率', waste_seat_minutes: '浪费座·分钟', find_seat_failure_rate: '找座失败率', reject_rate: '拒绝率' }
const confidence = { HIGH: '高', MEDIUM: '中', LOW: '低' }
const statuses = { QUEUED: '排队中', RUNNING: '运行中', DONE: '已完成', FAILED: '失败' }
const object = (value: unknown): value is Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value)
const finite = (value: unknown): value is number => typeof value === 'number' && Number.isFinite(value)
const graceValid = (value: unknown): value is number => finite(value) && Number.isInteger(value) && value >= 5 && value <= 60
const dateValid = (value: string) => /^\d{4}-\d{2}-\d{2}$/.test(value) && Number.isFinite(Date.parse(value)) && new Date(value).toISOString().slice(0, 10) === value
const loadHistory = (signal: AbortSignal) => apiGet('/admin/simulations/window', authOptions(signal))
const options = (signal: AbortSignal) => authOptions(AbortSignal.any([signal, AbortSignal.timeout(5_000)]))
async function loadPolicy(signal: AbortSignal) {
  const value = await apiGet('/policies/current', options(signal))
  if (!Number.isSafeInteger(value.policy_version) || value.policy_version < 1 || !graceValid(value.params?.grace_period_minutes)) throw new Error('生效政策缺少有效宽限期，无法发起模拟。')
  return value
}
function readAccepted(value: unknown): Schema['SimulationAccepted'] {
  if (!object(value) || typeof value.simulation_id !== 'string' || !value.simulation_id.trim() || typeof value.status !== 'string' || !Object.hasOwn(statuses, value.status) ||
    !finite(value.poll_after_seconds) || !Number.isSafeInteger(value.poll_after_seconds) || value.poll_after_seconds < 1 || value.poll_after_seconds > 2_147_483) throw new Error('提交结果读取失败，请重新读取模拟记录。')
  return value as Schema['SimulationAccepted']
}
function readReport(value: unknown, task: Task): Schema['Simulation'] {
  if (!object(value) || value.simulation_id !== task.accepted.simulation_id || typeof value.status !== 'string' || !Object.hasOwn(statuses, value.status) || !Array.isArray(value.results)) throw new Error('模拟响应的任务或状态无效。')
  if (value.status === 'DONE') {
    if (!object(value.baseline) || value.baseline.policy_version !== task.version || !object(value.baseline.params) || value.baseline.params.grace_period_minutes !== task.grace ||
      !object(value.candidate) || !object(value.candidate.params) || value.candidate.params.grace_period_minutes !== task.request.candidate_params.grace_period_minutes ||
      !object(value.window) || value.window.from !== task.request.window.from || value.window.to !== task.request.window.to || typeof value.direction_only !== 'boolean') throw new Error('模拟结果与所选参数不一致，请重新计算。')
    const rows = value.results
    if (rows.length !== 4 || new Set(rows.map((row: unknown) => object(row) ? row.key : undefined)).size !== 4 || !rows.every((row: unknown) => {
      if (!object(row) || typeof row.key !== 'string' || !Object.hasOwn(metrics, row.key) || !finite(row.baseline) || !finite(row.candidate) || !finite(row.delta)) return false
      const ratio = row.key !== 'waste_seat_minutes'
      return row.unit === (ratio ? 'ratio' : 'seat_minutes') && row.baseline >= 0 && row.candidate >= 0 && (!ratio || (row.baseline <= 1 && row.candidate <= 1)) &&
        Math.abs(row.candidate - row.baseline - row.delta) < 1e-8 && (row.confidence === undefined || (typeof row.confidence === 'string' && Object.hasOwn(confidence, row.confidence)))
    })) throw new Error('模拟结果不完整，请重新计算。')
  }
  if ((value.model_version !== undefined && value.model_version !== null && (typeof value.model_version !== 'string' || !value.model_version.trim())) ||
    (value.coverage !== undefined && (!finite(value.coverage) || value.coverage < 0 || value.coverage > 1)) ||
    (value.data_notes !== undefined && (!Array.isArray(value.data_notes) || !value.data_notes.every((note) => typeof note === 'string')))) throw new Error('模拟数据说明无效。')
  return value as Schema['Simulation']
}

function Report({ task, restart }: { task: Task; restart: () => void }) {
  const heading = useRef<HTMLHeadingElement>(null)
  const savedNotice = useRef<HTMLParagraphElement>(null)
  const [revision, setRevision] = useState(0)
  const [result, setResult] = useState<Schema['Simulation']>()
  const [error, setError] = useState<unknown>()
  const [reading, setReading] = useState(true)
  const [reason, setReason] = useState('')
  const [saved, setSaved] = useState<number>()
  const [validation, setValidation] = useState('')
  const write = useWrite()
  useEffect(() => { heading.current?.focus() }, [])
  useEffect(() => { if (saved !== undefined) savedNotice.current?.focus() }, [saved])
  useEffect(() => {
    const controller = new AbortController()
    let timer: ReturnType<typeof setTimeout> | undefined
    async function poll() {
      try {
        const report = readReport(await apiGet('/admin/simulations/{simulation_id}', { ...options(controller.signal), pathParams: { simulation_id: task.accepted.simulation_id } }), task)
        if (controller.signal.aborted) return
        setResult(report); setReading(false)
        if (report.status === 'QUEUED' || report.status === 'RUNNING') timer = setTimeout(() => { void poll() }, task.accepted.poll_after_seconds * 1_000)
      } catch (cause) {
        if (!controller.signal.aborted) { setError(cause); setReading(false) }
      }
    }
    void poll()
    return () => { controller.abort(); clearTimeout(timer) }
  }, [task, revision])
  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!reason.trim()) return setValidation('请输入新版本变更理由。')
    if (result?.status !== 'DONE' || error || reading || saved !== undefined) return
    const response = await write.run(async (idempotencyKey, signal) => {
      const current = await loadPolicy(signal)
      if (current.policy_version !== task.version) throw new Error('生效规则已更新，请重新模拟后保存。')
      const draft = await apiPost('/policies', { params: task.request.candidate_params, reason: reason.trim() }, { ...options(signal), idempotencyKey })
      if (!Number.isSafeInteger(draft.policy_version) || draft.policy_version < 1 || draft.policy_version === task.version) throw new Error('草稿保存结果读取失败，请重试。')
      return draft
    })
    if (response) setSaved(response.policy_version)
  }
  const report = !error && !reading ? result : undefined
  return <section className="sw-card" aria-labelledby="simulation-result-title">
    <h3 ref={heading} tabIndex={-1} id="simulation-result-title" className="font-semibold text-heading">政策对比结果</h3>
    <p role="status">{reading ? '正在读取模拟结果…' : error ? '结果读取失败，已暂停轮询。' : `任务${statuses[result?.status ?? task.accepted.status]}`}</p>
    <RequestError error={error} retry={() => { setReading(true); setError(undefined); setRevision((value) => value + 1) }} />
    {report?.status === 'FAILED' && <p className="sw-error" role="alert">{report.data_notes?.[0] ?? '本次计算未完成，请返回参数后重新计算。'}</p>}
    {report?.status === 'DONE' && <>
      {report.window?.from && report.window.to && <p>{report.window.from} 至 {shiftDate(report.window.to, -1)}</p>}
      <details className="text-sm sw-muted"><summary>计算详情</summary><p>规则版本：{task.version} · 数据覆盖：{report.coverage === undefined ? '待补充' : `${Number((report.coverage * 100).toFixed(2))}%`}</p>
        {report.model_version && <p>计算版本：{report.model_version}</p>}</details>
      <div className="overflow-x-auto" role="region" aria-label="政策模拟对比表，可横向滚动" tabIndex={0}>
        <table className="w-full min-w-120 text-left text-sm">
          <caption className="pb-3 text-left">签到宽限期 {task.grace} 分钟与 {task.request.candidate_params.grace_period_minutes} 分钟对比</caption>
          <thead><tr>{['指标', `当前 ${task.grace} 分钟`, `候选 ${task.request.candidate_params.grace_period_minutes} 分钟`, '变化', '数据充分程度'].map((label) => <th className="border-b border-line p-2" scope="col" key={label}>{label}</th>)}</tr></thead>
          <tbody>{report.results.map((row) => {
            const ratio = row.unit === 'ratio'
            const directional = report.direction_only || row.confidence === 'LOW' || row.confidence === undefined
            const format = (value: number) => `${Number((value * (ratio ? 100 : 1)).toFixed(2))}${ratio ? '%' : ' 座·分钟'}`
            return <tr key={row.key}><th className="border-b border-line p-2" scope="row">{metrics[row.key]}</th>
              <td className="border-b border-line p-2">{directional ? '趋势对比' : format(row.baseline)}</td>
              <td className="border-b border-line p-2">{directional ? '趋势对比' : format(row.candidate)}</td>
              <td className="border-b border-line p-2">{row.delta > 0 ? '增加' : row.delta < 0 ? '减少' : '不变'}{!directional && row.delta !== 0 && ` ${Number((Math.abs(row.delta) * (ratio ? 100 : 1)).toFixed(2))}${ratio ? ' 个百分点' : ' 座·分钟'}`}</td>
              <td className="border-b border-line p-2">{report.direction_only ? '仅方向' : row.confidence ? `${confidence[row.confidence]}${directional ? '（仅方向）' : ''}` : '未提供（仅方向）'}</td></tr>
          })}</tbody>
        </table>
      </div>
      {saved !== undefined ? <p ref={savedNotice} tabIndex={-1} role="status">版本 {saved} 已保存为草稿，未生效。<Link className="sw-link" to="/admin/policies">查看治理政策</Link></p> : <form onSubmit={save} onChange={() => { write.edited(); setValidation('') }}>
        <fieldset className="space-y-3" disabled={write.pending}>
          <label className="sw-field">新版本变更理由<input required value={reason} onChange={(event) => setReason(event.target.value)} /></label>
          <button className="sw-primary">{write.pending ? '保存中…' : '保存为政策草稿'}</button>
        </fieldset>
        {validation && <p role="alert" className="sw-error">{validation}</p>}
        <RequestError error={write.error} />
      </form>}
    </>}
    <button type="button" className="sw-button" disabled={write.pending} onClick={restart}>返回参数</button>
  </section>
}

export default function SimulationPage() {
  const heading = useRef<HTMLHeadingElement>(null)
  const [revision, setRevision] = useState(0)
  const policy = useQuery(loadPolicy, revision)
  const history = useQuery(loadHistory, revision)
  const available = 'data' in history ? history.data : undefined
  const defaultTo = available?.to ? shiftDate(available.to, -1) : undefined
  const defaultFrom = available?.to && available.from ? [available.from, shiftDate(available.to, -28)].sort().at(-1) : undefined
  const [task, setTask] = useState<Task>()
  const [validation, setValidation] = useState('')
  const write = useWrite()
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!('data' in policy) || !policy.data.params) return
    const fields = new FormData(event.currentTarget)
    const from = String(fields.get('from'))
    const end = String(fields.get('to'))
    const to = dateValid(end) ? shiftDate(end, 1) : ''
    const grace = Number(fields.get('grace'))
    if (!dateValid(from) || !dateValid(to) || from >= to || to > shanghaiToday()) return setValidation('请选择有效历史区间，结束日期不能早于开始日期，且须早于今天。')
    if (!graceValid(grace) || grace === policy.data.params.grace_period_minutes) return setValidation('候选宽限期须为 5–60 分钟的整数，且与当前不同。')
    if (policy.data.params.grace_period_minutes !== 30 || grace !== 60) return setValidation('当前模拟仅支持当前 30 分钟与候选 60 分钟的对比。')
    const request: Schema['SimulationCreateRequest'] = { baseline: 'current', candidate_params: { grace_period_minutes: grace }, window: { from, to } }
    const accepted = await write.run(async (idempotencyKey, signal) => readAccepted(await apiPost('/admin/simulations', request, { ...options(signal), idempotencyKey })))
    if (accepted) setTask({ accepted, request, version: policy.data.policy_version, grace: policy.data.params.grace_period_minutes! })
  }
  return <section className="space-y-4">
    <h2 ref={heading} tabIndex={-1} className="sw-title">政策效果模拟</h2>
    <p>签到多给30分钟，会让更多人坐下，还是让座位空等更久？选择历史日期，对比30分钟与60分钟两种规则。</p>
    {task ? <Report task={task} restart={() => { setTask(undefined); write.edited(); setRevision((value) => value + 1); heading.current?.focus() }} /> : <>
      {policy.loading ? <p role="status">正在读取生效政策…</p> : 'error' in policy ? <RequestError error={policy.error} retry={() => setRevision((value) => value + 1)} /> : <form className="sw-card" onSubmit={submit} onChange={() => { write.edited(); setValidation('') }}>
        <h3 className="font-semibold text-heading">当前签到宽限期：{policy.data.params?.grace_period_minutes} 分钟</h3>
        {history.loading ? <p role="status">正在查找可用历史…</p> : 'error' in history ? <RequestError error={history.error} retry={() => setRevision((value) => value + 1)} /> :
          available?.from && defaultTo ? <p className="sw-muted text-sm">可用历史：{available.from} 至 {defaultTo}</p> : <p>暂无历史记录。完成预约使用后可在这里比较规则。</p>}
        <fieldset className="space-y-3" disabled={write.pending}>
          <div className="grid gap-3 sm:grid-cols-3">
            <label className="sw-field">开始日期<input key={defaultFrom} type="date" name="from" min={available?.from ?? undefined} defaultValue={defaultFrom} max={shiftDate(shanghaiToday(), -1)} required /></label>
            <label className="sw-field">结束日期<input key={defaultTo} type="date" name="to" min={available?.from ?? undefined} defaultValue={defaultTo} max={shiftDate(shanghaiToday(), -1)} required /></label>
            <label className="sw-field">候选签到宽限期（分钟）<input type="number" name="grace" min="5" max="60" step="1" required defaultValue={60} /></label>
          </div>
          <button className="sw-primary" disabled={!available?.from || !available.to}>{write.pending ? '提交中…' : '发起模拟'}</button>
        </fieldset>
        {validation && <p role="alert" className="sw-error">{validation}</p>}
        <RequestError error={write.error} />
      </form>}
    </>}
  </section>
}
