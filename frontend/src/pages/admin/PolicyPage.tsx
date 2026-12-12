import { useCallback, useState, type FormEvent } from 'react'
import { apiGet, apiPost } from '../../api/client'
import type { components } from '../../api/schema'
import { authOptions } from '../../auth/session'
import Pagination from '../Pagination'
import RequestError from '../RequestError'
import { useQuery, useWrite } from '../requestState'
import { displayTime } from '../time'

type Params = components['schemas']['PolicyParams']
type Rule = components['schemas']['CreditRule']
type Policy = components['schemas']['Policy']
type Tier = components['schemas']['CreditPriorityTier']
const numericFields = [
  { key: 'grace_period_minutes', label: '签到宽限期（分钟）', min: 5, max: 30 },
  { key: 'credit_threshold', label: '信用阈值' },
  { key: 'oversell_ratio_max', label: '超额比例上限', min: 0, max: 1, step: 'any' },
  { key: 'waitlist_capacity_per_slot', label: '单时段候补容量', min: 0 },
  { key: 'waitlist_confirm_timeout_minutes', label: '候补确认时限（分钟）', min: 1 },
  { key: 'peak_rotation_interval_minutes', label: '高峰轮换间隔（分钟）', min: 1 },
] as const
const loadCurrent = (signal: AbortSignal) => apiGet('/policies/current', authOptions(signal))
const loadRules = (signal: AbortSignal) => apiGet('/credit/rules', authOptions(signal))
const statusLabel = { ACTIVE: '生效中', DRAFT: '草稿', RETIRED: '已停用' }
const integer = (value: unknown): value is number => typeof value === 'number' && Number.isSafeInteger(value)

function PolicyForm({ policy, params: initialParams, rules, saved }: { policy: Policy; params: Params; rules: Rule[]; saved: (version: number) => void }) {
  const [tierRows, setTierRows] = useState(() => (initialParams.credit_priority_tiers ?? []).map((tier) => ({ id: crypto.randomUUID(), ...tier })))
  const [validation, setValidation] = useState('')
  const write = useWrite()
  const edit = () => { setValidation(''); write.edited() }
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const data = new FormData(event.currentTarget)
    const reason = String(data.get('reason')).trim()
    if (!reason) return setValidation('请输入草稿变更理由。')
    const readNumber = (name: string) => {
      const text = data.get(name)
      return typeof text === 'string' && text.trim() ? Number(text) : Number.NaN
    }
    const params: Params = {}
    for (const field of numericFields) {
      const value = readNumber(field.key)
      const ratio = field.key === 'oversell_ratio_max'
      if (!(ratio ? Number.isFinite(value) : integer(value)) ||
          ('min' in field && value < field.min) || ('max' in field && value > field.max)) return setValidation(`${field.label}超出允许范围。`)
      if (value !== initialParams[field.key]) params[field.key] = value
    }
    const single = readNumber('single')
    const daily = readNumber('daily')
    if (!integer(single) || !integer(daily) || single < 30 || daily < single || single % 30 || daily % 30) return setValidation('时长必须为 30 分钟整数倍，且当日上限不得小于单次上限。')
    if (single !== initialParams.max_booking_minutes?.single || daily !== initialParams.max_booking_minutes?.daily) params.max_booking_minutes = { single, daily }
    const tiers: Tier[] = tierRows.map(({ id }) => ({ min_score: readNumber(`score-${id}`), advance_booking_hours: readNumber(`hours-${id}`) }))
    if (tiers.some((tier) => !integer(tier.min_score) || !integer(tier.advance_booking_hours) || tier.advance_booking_hours < 0) ||
      new Set(tiers.map((tier) => tier.min_score)).size !== tiers.length) return setValidation('预约优先级须为整数，提前小时数不得为负，最低分不能重复。')
    const previousTiers = initialParams.credit_priority_tiers ?? []
    if (tiers.length !== previousTiers.length || tiers.some((tier, index) => tier.min_score !== previousTiers[index]?.min_score ||
      tier.advance_booking_hours !== previousTiers[index]?.advance_booking_hours)) params.credit_priority_tiers = tiers
    const deltas: [string, number][] = []
    for (const [index, rule] of rules.entries()) {
      const value = readNumber(`rule-${index}`)
      if (!integer(value)) return setValidation(`${rule.code} 的分值须为整数。`)
      if (value !== rule.delta) deltas.push([rule.code, value])
    }
    if (deltas.length) params.credit_rule_deltas = Object.fromEntries(deltas)
    if (!Object.keys(params).length) return setValidation('请至少修改一项参数或规则。')
    const draft = await write.run((idempotencyKey, signal) => apiPost('/policies', { params, reason }, { ...authOptions(signal), idempotencyKey }))
    if (draft) saved(draft.policy_version)
  }
  return <form className="sw-card" onSubmit={submit} onChange={edit}>
    <h3 className="font-semibold text-heading">从生效版本 {policy.policy_version} 新建草稿</h3>
    <fieldset className="space-y-4" disabled={write.pending}>
      <div className="grid gap-2 sm:grid-cols-2">
        {numericFields.map((field) => <label className="sw-field" key={field.key}>{field.label}
          <input name={field.key} type="number" defaultValue={initialParams[field.key]} required min={'min' in field ? field.min : undefined}
            max={'max' in field ? field.max : undefined} step={'step' in field ? field.step : 1} /></label>)}
        <label className="sw-field">单次时长上限（分钟）<input name="single" type="number" min="30" step="30" required defaultValue={initialParams.max_booking_minutes?.single} /></label>
        <label className="sw-field">当日时长上限（分钟）<input name="daily" type="number" min="30" step="30" required defaultValue={initialParams.max_booking_minutes?.daily} /></label>
      </div>
      <fieldset className="space-y-2 rounded-lg border border-line p-3">
        <legend>信用优先级</legend>
        {tierRows.map(({ id, min_score, advance_booking_hours }, index) => <div key={id} className="grid gap-2 sm:grid-cols-3">
          <label className="sw-field">第 {index + 1} 档最低分<input name={`score-${id}`} type="number" required step="1" defaultValue={min_score} /></label>
          <label className="sw-field">第 {index + 1} 档提前预约小时<input name={`hours-${id}`} type="number" min="0" required step="1" defaultValue={advance_booking_hours} /></label>
          <button className="sw-button w-fit self-end" type="button" onClick={() => { setTierRows((rows) => rows.filter((row) => row.id !== id)); edit() }}>移除第 {index + 1} 档</button>
        </div>)}
        <button className="sw-button" type="button" onClick={() => { setTierRows((rows) => [...rows, { id: crypto.randomUUID(), min_score: 0, advance_booking_hours: 0 }]); edit() }}>添加优先级</button>
      </fieldset>
      <fieldset className="space-y-2 rounded-lg border border-line p-3">
        <legend>计分规则</legend>
        {!rules.length && <p>服务未返回可配置计分规则。</p>}
        {rules.map((rule, index) => <label className="sw-field" key={rule.code}>{rule.description}（{rule.code}）分值
          <input name={`rule-${index}`} type="number" step="1" required defaultValue={rule.delta} /></label>)}
      </fieldset>
      <label className="sw-field">草稿变更理由<input name="reason" required /></label>
      <button className="sw-primary">{write.pending ? '保存中…' : '保存为草稿'}</button>
    </fieldset>
    {validation && <p className="sw-error" role="alert">{validation}</p>}
    <RequestError error={write.error} />
  </form>
}

function ActivateForm({ version, activated }: { version: number; activated: () => void }) {
  const [validation, setValidation] = useState('')
  const write = useWrite()
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const fields = new FormData(event.currentTarget)
    const reason = String(fields.get('reason')).trim()
    if (!reason || fields.get('confirm') !== 'on') return setValidation('请输入生效理由并确认。')
    const result = await write.run((idempotencyKey, signal) => apiPost('/policies/{version}/activate', { reason, confirm: true }, {
      ...authOptions(signal), idempotencyKey, pathParams: { version: String(version) },
    }))
    if (result) activated()
  }
  return <form className="sw-card" onChange={() => { write.edited(); setValidation('') }} onSubmit={submit}>
    <h3 className="font-semibold text-heading">生效确认：版本 {version}</h3>
    <p>选择历史版本会回滚生效指针，不修改历史记录。</p>
    <fieldset className="space-y-2" disabled={write.pending}>
      <label className="sw-field">生效理由<input name="reason" required /></label>
      <label className="flex items-center gap-2"><input type="checkbox" name="confirm" required />确认切换生效版本</label>
      <button className="sw-primary">{write.pending ? '切换中…' : '确认生效'}</button>
    </fieldset>
    {validation && <p className="sw-error" role="alert">{validation}</p>}
    <RequestError error={write.error} />
  </form>
}

export default function PolicyPage() {
  const [revision, setRevision] = useState(0)
  const [page, setPage] = useState(0)
  const [version, setVersion] = useState<number>()
  const [notice, setNotice] = useState('')
  const reload = () => setRevision((value) => value + 1)
  const current = useQuery(loadCurrent, revision)
  const rules = useQuery(loadRules, revision)
  const loadVersions = useCallback((signal: AbortSignal) => apiGet('/policies', { ...authOptions(signal), query: { page: String(page) } }), [page])
  const versions = useQuery(loadVersions, revision)
  const draftData = !current.loading && 'data' in current && current.data.params && !rules.loading && 'data' in rules
    ? { policy: current.data, params: current.data.params, rules: rules.data.items } : undefined
  return <section className="space-y-3">
    <h2 className="sw-title">治理政策</h2>
    {notice && <p role="status">{notice}</p>}
    {current.loading || rules.loading ? <p role="status">正在读取政策参数与计分规则…</p> : <>
      {'error' in current && <RequestError error={current.error} retry={reload} />}
      {'error' in rules && <RequestError error={rules.error} retry={reload} />}
      {'data' in current && !current.data.params && <div className="sw-error" role="alert">
        <p>未返回完整政策参数，暂时无法新建草稿。</p>
        <button className="sw-button" type="button" onClick={reload}>重试</button>
      </div>}
      {draftData && <PolicyForm key={`${draftData.policy.policy_version}-${revision}`} {...draftData} saved={(created) => {
        setNotice(`版本 ${created} 已保存为草稿，未生效。`); setPage(0); reload()
      }} />}
    </>}
    <div className="sw-card">
      <h3 className="font-semibold text-heading">政策版本</h3>
      {versions.loading ? <p role="status">正在读取版本…</p> : 'error' in versions ? <RequestError error={versions.error} retry={reload} /> : <>
        {!versions.data.items.length && <p>暂无版本。</p>}
        <ul className="space-y-2">{versions.data.items.map((item) => <li className="flex flex-wrap items-center gap-2 border-t border-line pt-2" key={item.policy_version}>
          <span>版本 {item.policy_version} · {statusLabel[item.status]}{item.effective_at && ` · ${displayTime(item.effective_at)}`}{item.reason && ` · ${item.reason}`}</span>
          {item.status !== 'ACTIVE' && <button type="button" className="sw-button" aria-pressed={version === item.policy_version} onClick={() => setVersion(item.policy_version)}>
            {item.status === 'DRAFT' ? '激活' : '回滚到'}版本 {item.policy_version}</button>}
        </li>)}</ul>
        <Pagination {...versions.data} change={setPage} />
      </>}
    </div>
    {version !== undefined && <ActivateForm key={version} version={version} activated={() => {
      setNotice(`版本 ${version} 已生效。`); setVersion(undefined); reload()
    }} />}
  </section>
}
