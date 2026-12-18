import { useEffect, useRef, useState, type FormEvent } from 'react'
import { Link } from 'react-router'
import { apiGet, apiPost } from '../../api/client'
import type { components } from '../../api/schema'
import { authOptions } from '../../auth/session'
import RequestError from '../RequestError'
import { useQuery, useWrite } from '../requestState'
import { shiftDate, utcToday } from '../time'

type Schema = components['schemas']
type Policy = { policy_version: number; params?: Record<string, unknown> }
type Values = { grace: number; away: number; single: number; daily: number }
type Task = {
  accepted: Schema['SimulationAccepted']
  request: Schema['SimulationCreateRequest']
  version: number
  baseline: Values
}

const resultLabels: Record<string, string> = {
  effective_utilization: '有效利用率',
  waste_seat_minutes: '未使用座位分钟',
  missed_check_in_rate: '未按时签到率',
  rejected_booking_rate: '规则拒绝预约率',
}
const statuses = { QUEUED: '排队中', RUNNING: '运行中', DONE: '已完成', FAILED: '失败' }
const fieldDefs = [
  { name: 'grace', label: '候选签到宽限期（分钟）', min: 5, max: 60, current: '签到宽限期' },
  { name: 'away', label: '候选暂离超时（分钟）', min: 5, max: 60, current: '暂离超时' },
  { name: 'single', label: '候选单次预约上限（分钟）', min: 30, max: 240, current: '单次预约上限' },
  { name: 'daily', label: '候选单日预约上限（分钟）', min: 60, max: 720, current: '单日预约上限' },
] as const
const object = (value: unknown): value is Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value)
const finite = (value: unknown): value is number => typeof value === 'number' && Number.isFinite(value)
const intIn = (value: unknown, min: number, max: number): value is number => finite(value) && Number.isInteger(value) && value >= min && value <= max
const dateValid = (value: string) => /^\d{4}-\d{2}-\d{2}$/.test(value) && Number.isFinite(Date.parse(value)) && new Date(value).toISOString().slice(0, 10) === value

function readValues(params: unknown): Values | undefined {
  if (!object(params) || !object(params.max_booking_minutes)) return undefined
  const limits = params.max_booking_minutes
  if (!intIn(params.grace_period_minutes, 5, 60) || !intIn(params.away_timeout_minutes, 5, 60) ||
    !intIn(limits.single, 30, 240) || !intIn(limits.daily, 60, 720)) return undefined
  return { grace: params.grace_period_minutes, away: params.away_timeout_minutes, single: limits.single, daily: limits.daily }
}

const loadHistory = (signal: AbortSignal) => apiGet('/admin/simulations/window', authOptions(signal))
const options = (signal: AbortSignal) => authOptions(AbortSignal.any([signal, AbortSignal.timeout(5_000)]))

async function loadPolicy(signal: AbortSignal): Promise<Policy> {
  const value = await apiGet('/policies/current', options(signal))
  if (!Number.isSafeInteger(value.policy_version) || value.policy_version < 1 || !object(value.params)) {
    throw new Error('当前生效政策读取不完整，无法发起模拟。')
  }
  if (!readValues(value.params)) {
    throw new Error('当前生效政策缺少有效的签到宽限期、暂离超时、单次或单日预约上限，请先在治理政策中补全。')
  }
  return value as Policy
}

function readAccepted(value: unknown): Schema['SimulationAccepted'] {
  if (!object(value) || typeof value.simulation_id !== 'string' || !value.simulation_id.trim() || typeof value.status !== 'string' || !Object.hasOwn(statuses, value.status) ||
    !finite(value.poll_after_seconds) || !Number.isSafeInteger(value.poll_after_seconds) || value.poll_after_seconds < 1 || value.poll_after_seconds > 2_147_483) {
    throw new Error('提交结果读取失败，请重新提交模拟。')
  }
  return value as Schema['SimulationAccepted']
}

function sameValue(actual: unknown, expected: unknown): boolean {
  if (object(expected)) {
    if (!object(actual) || Object.keys(actual).length !== Object.keys(expected).length) return false
    return Object.keys(expected).every((key) => Object.hasOwn(actual, key) && sameValue(actual[key], expected[key]))
  }
  return actual === expected
}

function readReport(value: unknown, task: Task): Schema['Simulation'] {
  if (!object(value) || value.simulation_id !== task.accepted.simulation_id || typeof value.status !== 'string' || !Object.hasOwn(statuses, value.status) || !Array.isArray(value.results)) {
    throw new Error('模拟响应的任务或状态无效，请重新提交模拟。')
  }
  if (value.data_notes !== undefined && (!Array.isArray(value.data_notes) || !value.data_notes.every((note) => typeof note === 'string'))) {
    throw new Error('模拟数据说明无效，请重新提交模拟。')
  }
  if (value.model_version !== undefined && value.model_version !== null && (typeof value.model_version !== 'string' || !value.model_version.trim())) {
    throw new Error('模拟计算版本无效，请重新提交模拟。')
  }
  if (value.coverage !== undefined && (!finite(value.coverage) || value.coverage < 0 || value.coverage > 1)) {
    throw new Error('模拟数据覆盖比例无效，请重新提交模拟。')
  }
  if (value.status === 'FAILED') {
    if (value.results.length !== 0) throw new Error('失败的模拟不应包含对比数值，请重新提交模拟。')
    return value as Schema['Simulation']
  }
  if (value.status !== 'DONE') return value as Schema['Simulation']
  if (!object(value.baseline) || value.baseline.policy_version !== task.version || !object(value.baseline.params) ||
    !object(value.candidate) || !object(value.candidate.params) ||
    !object(value.window) || value.window.from !== task.request.window.from || value.window.to !== task.request.window.to ||
    typeof value.direction_only !== 'boolean' || !finite(value.coverage)) {
    throw new Error('模拟结果与所选政策或日期不一致，请重新提交模拟。')
  }
  const baseline = readValues(value.baseline.params)
  if (!baseline || baseline.grace !== task.baseline.grace || baseline.away !== task.baseline.away || baseline.single !== task.baseline.single || baseline.daily !== task.baseline.daily ||
    !sameValue(value.candidate.params, task.request.candidate_params)) {
    throw new Error('模拟结果使用的政策参数与本次请求不一致，请重新提交模拟。')
  }
  const rows = value.results
  const keys = new Set(rows.map((row: unknown) => object(row) ? row.key : undefined))
  if (rows.length !== 4 || keys.size !== 4 || !rows.every((row: unknown) => {
    if (!object(row) || typeof row.key !== 'string' || !Object.hasOwn(resultLabels, row.key) ||
      !finite(row.baseline) || !finite(row.candidate) || !finite(row.delta)) return false
    const ratio = row.key !== 'waste_seat_minutes'
    return row.unit === (ratio ? 'ratio' : 'seat_minutes') && row.baseline >= 0 && row.candidate >= 0 &&
      (!ratio || (row.baseline <= 1 && row.candidate <= 1)) &&
      Math.abs(row.candidate - row.baseline - row.delta) < 1e-8
  })) {
    throw new Error('模拟结果不完整或与请求不一致，请重新提交模拟。')
  }
  return value as Schema['Simulation']
}

function formatNumber(value: number) {
  return Number(value.toFixed(2)).toString()
}
function formatValue(row: Schema['SimulationResultRow']) {
  return row.unit === 'ratio' ? `${formatNumber(row.baseline * 100)}%` : `${formatNumber(row.baseline)} 座·分钟`
}
function formatCandidate(row: Schema['SimulationResultRow']) {
  return row.unit === 'ratio' ? `${formatNumber(row.candidate * 100)}%` : `${formatNumber(row.candidate)} 座·分钟`
}
function formatDelta(row: Schema['SimulationResultRow']) {
  if (row.delta === 0) return '无变化'
  const sign = row.delta > 0 ? '+' : '-'
  const absolute = Math.abs(row.delta)
  return row.unit === 'ratio'
    ? `${sign}${formatNumber(absolute * 100)} 个百分点`
    : `${sign}${formatNumber(absolute)} 座·分钟`
}

function changeSummary(request: Schema['SimulationCreateRequest'], baseline: Values) {
  const candidate = request.candidate_params
  const changes: string[] = []
  if (candidate.grace_period_minutes !== undefined && candidate.grace_period_minutes !== baseline.grace) {
    changes.push(`签到宽限期 ${baseline.grace} → ${candidate.grace_period_minutes} 分钟`)
  }
  if (candidate.away_timeout_minutes !== undefined && candidate.away_timeout_minutes !== baseline.away) {
    changes.push(`暂离超时 ${baseline.away} → ${candidate.away_timeout_minutes} 分钟`)
  }
  const limits = candidate.max_booking_minutes
  if (limits?.single !== undefined && limits.single !== baseline.single) {
    changes.push(`单次预约上限 ${baseline.single} → ${limits.single} 分钟`)
  }
  if (limits?.daily !== undefined && limits.daily !== baseline.daily) {
    changes.push(`单日预约上限 ${baseline.daily} → ${limits.daily} 分钟`)
  }
  return changes.join('；')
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
        setResult(report)
        setReading(false)
        if (report.status === 'QUEUED' || report.status === 'RUNNING') {
          timer = setTimeout(() => { void poll() }, task.accepted.poll_after_seconds * 1_000)
        }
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
      if (current.policy_version !== task.version) throw new Error('生效规则已更新，请重新模拟后保存草稿。')
      const draft = await apiPost('/policies', { params: task.request.candidate_params, reason: reason.trim() }, { ...options(signal), idempotencyKey })
      if (!Number.isSafeInteger(draft.policy_version) || draft.policy_version < 1 || draft.policy_version === task.version) {
        throw new Error('草稿保存结果读取失败，请重试。')
      }
      return draft
    })
    if (response) setSaved(response.policy_version)
  }

  const report = !error && !reading ? result : undefined
  return <section className="sw-card" aria-labelledby="simulation-result-title">
    <h3 ref={heading} tabIndex={-1} id="simulation-result-title" className="text-base font-semibold text-heading">政策对比结果</h3>
    <p role="status">{reading ? '正在读取模拟结果…' : error ? '结果读取失败，已暂停轮询。' : `任务${statuses[result?.status ?? task.accepted.status]}`}</p>
    <RequestError error={error} retry={() => { setReading(true); setError(undefined); setRevision((value) => value + 1) }} />
    {report?.status === 'FAILED' && <p className="sw-error" role="alert">{report.data_notes?.[0] ?? '本次模拟未完成，请调整历史日期区间后重新提交。'}</p>}
    {report?.status === 'DONE' && <>
      {report.window?.from && report.window.to && <p>{report.window.from} 至 {shiftDate(report.window.to, -1)}</p>}
      <details className="text-sm sw-muted"><summary>计算详情</summary>
        <p className="flex flex-wrap gap-x-3">
          <span>基线规则版本：{task.version}</span>
          <span>数据覆盖：{report.coverage === undefined ? '未记录' : `${formatNumber(report.coverage * 100)}%`}（窗口内有预约记录的日期占比）</span>
        </p>
        {report.model_version && <p>重放版本：{report.model_version}</p>}
        {report.data_notes && report.data_notes.length > 0 && <ul className="list-disc pl-5">{report.data_notes.map((note) => <li key={note}>{note}</li>)}</ul>}
      </details>
      <div className="overflow-x-auto" role="region" aria-label="政策模拟对比表，可横向滚动" tabIndex={0}>
        <table className="w-full min-w-120 text-left text-sm">
          <caption className="pb-3 text-left">政策对比：{changeSummary(task.request, task.baseline)}</caption>
          <thead><tr>{['指标', '当前政策', '候选政策', '变化'].map((label) => <th className="border-b border-line p-2" scope="col" key={label}>{label}</th>)}</tr></thead>
          <tbody>{report.results.map((row) => <tr key={row.key}>
            <th className="border-b border-line p-2" scope="row">{resultLabels[row.key]}</th>
            <td className="border-b border-line p-2">{formatValue(row)}</td>
            <td className="border-b border-line p-2">{formatCandidate(row)}</td>
            <td className="border-b border-line p-2">{formatDelta(row)}</td>
          </tr>)}</tbody>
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
  const maxEnd = shiftDate(utcToday(), -1)
  const [task, setTask] = useState<Task>()
  const [validation, setValidation] = useState('')
  const write = useWrite()

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!('data' in policy) || !policy.data.params) return
    const baseline = readValues(policy.data.params)
    if (!baseline) return setValidation('当前生效政策缺少有效的模拟参数，请先在治理政策中补全。')
    const fields = new FormData(event.currentTarget)
    const from = String(fields.get('from'))
    const end = String(fields.get('to'))
    const to = dateValid(end) ? shiftDate(end, 1) : ''
    if (!dateValid(from) || !dateValid(to)) return setValidation('请选择有效的开始和结束日期。')
    if (from >= to) return setValidation('开始日期必须早于结束日期。')
    if (to > utcToday()) return setValidation('结束日期不能晚于 UTC 今天的前一天（历史窗口按 UTC 日期且不含结束日次日）。')
    if (Math.round((Date.parse(to) - Date.parse(from)) / 86_400_000) > 93) return setValidation('一次最多比较 93 天，请缩短日期区间。')

    const candidate: Schema['SimulationCandidateParams'] = {}
    const values: Record<string, number> = {}
    for (const field of fieldDefs) {
      const raw = String(fields.get(field.name) ?? '').trim()
      const parsed = Number(raw)
      if (raw === '' || !intIn(parsed, field.min, field.max)) {
        return setValidation(`${field.label.replace('候选', '').replace('（分钟）', '')}须为 ${field.min}–${field.max} 分钟的整数。`)
      }
      values[field.name] = parsed
    }
    if (values.grace !== baseline.grace) candidate.grace_period_minutes = values.grace
    if (values.away !== baseline.away) candidate.away_timeout_minutes = values.away
    const limits: { single?: number; daily?: number } = {}
    if (values.single !== baseline.single) limits.single = values.single
    if (values.daily !== baseline.daily) limits.daily = values.daily
    if (Object.keys(limits).length > 0) candidate.max_booking_minutes = limits
    if (Object.keys(candidate).length === 0) {
      return setValidation('候选政策至少修改一项可模拟参数（签到宽限期、暂离超时、单次预约上限、单日预约上限）。')
    }
    const request: Schema['SimulationCreateRequest'] = { baseline: 'current', candidate_params: candidate, window: { from, to } }
    const accepted = await write.run(async (idempotencyKey, signal) => readAccepted(await apiPost('/admin/simulations', request, { ...options(signal), idempotencyKey })))
    if (accepted) setTask({ accepted, request, version: policy.data.policy_version, baseline })
  }

  return <section className="space-y-4">
    <h2 ref={heading} tabIndex={-1} className="sw-title">政策效果模拟</h2>
    <p>按所选日期重放已记录的历史预约与使用事件。</p>
    {task ? <Report task={task} restart={() => { setTask(undefined); write.edited(); setValidation(''); setRevision((value) => value + 1); heading.current?.focus() }} /> : <>
      {policy.loading ? <p role="status">正在读取生效政策…</p> : 'error' in policy ? <RequestError error={policy.error} retry={() => setRevision((value) => value + 1)} /> :
        <form className="sw-card" onSubmit={submit} noValidate onChange={() => { write.edited(); setValidation('') }}>
          <div className="mb-3 space-y-2">
            <h3 className="font-semibold text-heading">当前生效政策</h3>
            <dl className="grid grid-cols-2 gap-2 sm:grid-cols-4">
              <div className="rounded-xl border border-line bg-code px-3 py-2"><dt className="sw-muted text-xs">签到宽限期</dt><dd className="mt-0.5 font-semibold text-heading">{readValues(policy.data.params)?.grace} 分钟</dd></div>
              <div className="rounded-xl border border-line bg-code px-3 py-2"><dt className="sw-muted text-xs">暂离超时</dt><dd className="mt-0.5 font-semibold text-heading">{readValues(policy.data.params)?.away} 分钟</dd></div>
              <div className="rounded-xl border border-line bg-code px-3 py-2"><dt className="sw-muted text-xs">单次预约上限</dt><dd className="mt-0.5 font-semibold text-heading">{readValues(policy.data.params)?.single} 分钟</dd></div>
              <div className="rounded-xl border border-line bg-code px-3 py-2"><dt className="sw-muted text-xs">单日预约上限</dt><dd className="mt-0.5 font-semibold text-heading">{readValues(policy.data.params)?.daily} 分钟</dd></div>
            </dl>
          </div>
          {history.loading ? <p role="status">正在查找可用历史…</p> : 'error' in history ? <RequestError error={history.error} retry={() => setRevision((value) => value + 1)} /> :
            available?.from && defaultTo ? <p className="sw-muted text-sm">可用历史：{available.from} 至 {defaultTo}</p> : <p className="sw-error" role="status">暂无历史预约记录，无法重放。请先完成预约与签到记录后再试。</p>}
          <fieldset className="space-y-3" disabled={write.pending}>
            <div className="grid gap-3 sm:grid-cols-2">
              <label className="sw-field">开始日期<input key={defaultFrom} type="date" name="from" min={available?.from ?? undefined} defaultValue={defaultFrom} max={maxEnd} required /></label>
              <label className="sw-field">结束日期<input key={defaultTo} type="date" name="to" min={available?.from ?? undefined} defaultValue={defaultTo} max={maxEnd} required /></label>
            </div>
            <div className="grid gap-3 sm:grid-cols-2">
              {fieldDefs.map((field) => {
                const baseline = readValues(policy.data.params)!
                const current = field.name === 'grace' ? baseline.grace : field.name === 'away' ? baseline.away : field.name === 'single' ? baseline.single : baseline.daily
                return <div className="space-y-1" key={field.name}>
                  <label className="sw-field" htmlFor={`candidate-${field.name}`}>{field.label}
                    <input id={`candidate-${field.name}`} type="number" name={field.name} min={field.min} max={field.max} step="1" required defaultValue={current} />
                  </label>
                  <p className="text-xs sw-muted">当前：{current} 分钟</p>
                </div>
              })}
            </div>
            <button className="sw-primary" disabled={!available?.from || !available.to}>{write.pending ? '提交中…' : '发起模拟'}</button>
          </fieldset>
          {validation && <p role="alert" className="sw-error">{validation}</p>}
          <RequestError error={write.error} />
        </form>}
    </>}
  </section>
}
