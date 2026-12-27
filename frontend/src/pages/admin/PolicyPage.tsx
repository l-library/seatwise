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
  { key: 'grace_period_minutes', label: '签到宽限期（分钟）', min: 5, max: 60, help: '例如30分钟：预约10:00开始，须在10:30前签到。' },
  { key: 'credit_threshold', label: '预约所需最低信用分', min: 0, max: 100, help: '例如60分：低于60分暂停预约。' },
  { key: 'oversell_ratio_max', label: '超额预约比例上限（%）', min: 0, max: 100, step: 'any', help: '例如5%：100个座位最多增加5个预约名额。' },
  { key: 'waitlist_capacity_per_slot', label: '每个时段最多候补人数', min: 0, help: '例如20人：候补队列满20人后停止接收。' },
  { key: 'waitlist_confirm_timeout_minutes', label: '候补获位后确认时限（分钟）', min: 1, help: '确认时限从生成待确认补位起算，截止时间见候补页；不发送离页通知。' },
  { key: 'peak_rotation_interval_minutes', label: '高峰期轮换间隔（分钟）', min: 1, help: '例如120分钟：高峰期每2小时安排一轮使用。' },
] as const
const loadCurrent = (signal: AbortSignal) => apiGet('/policies/current', authOptions(signal))
const loadRules = (signal: AbortSignal) => apiGet('/credit/rules', authOptions(signal))
const statusLabel = { ACTIVE: '生效中', DRAFT: '草稿', RETIRED: '已停用' }
const integer = (value: unknown): value is number => typeof value === 'number' && Number.isSafeInteger(value)
const formatValue = (value: number | undefined, unit: string) => value === undefined ? '未配置' : `${value} ${unit}`
const formatPercent = (value: number | undefined) => value === undefined ? '未配置' : `${Number((value * 100).toFixed(2))}%`
const sectionLinks = [
  { id: 'policy-booking', title: '预约与签到规则' },
  { id: 'policy-duration', title: '预约时长与候补' },
  { id: 'policy-credit', title: '信用优先预约' },
  { id: 'policy-scoring', title: '计分规则' },
  { id: 'policy-draft', title: '草稿与保存' },
] as const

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
      const stored = ratio ? value / 100 : value
      if (stored !== initialParams[field.key]) params[field.key] = stored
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
      if (!integer(value)) return setValidation(`${rule.description}的分值须为整数。`)
      if (value !== rule.delta) deltas.push([rule.code, value])
    }
    if (deltas.length) params.credit_rule_deltas = Object.fromEntries(deltas)
    if (!Object.keys(params).length) return setValidation('请至少修改一项参数或规则。')
    const draft = await write.run((idempotencyKey, signal) => apiPost('/policies', { params, reason }, { ...authOptions(signal), idempotencyKey }))
    if (draft) saved(draft.policy_version)
  }
  const summaryItems = [
    { label: '签到宽限期', value: formatValue(initialParams.grace_period_minutes, '分钟') },
    { label: '最低信用分', value: formatValue(initialParams.credit_threshold, '分') },
    { label: '超额比例上限', value: formatPercent(initialParams.oversell_ratio_max) },
    { label: '单次上限', value: formatValue(initialParams.max_booking_minutes?.single, '分钟') },
    { label: '当日上限', value: formatValue(initialParams.max_booking_minutes?.daily, '分钟') },
  ]
  const renderNumericField = (key: (typeof numericFields)[number]['key']) => {
    const field = numericFields.find((item) => item.key === key)
    if (!field) return null
    return <div key={field.key}><label className="sw-field">{field.label}
      <input name={field.key} type="number" defaultValue={field.key === 'oversell_ratio_max' ? (initialParams[field.key] ?? 0) * 100 : initialParams[field.key]} required min={'min' in field ? field.min : undefined}
        max={'max' in field ? field.max : undefined} step={'step' in field ? field.step : 1} aria-describedby={`hint-${field.key}`} /></label>
      <p id={`hint-${field.key}`} className="sw-muted text-xs">{field.help}</p></div>
  }
  return <form className="sw-card" onSubmit={submit} onChange={edit}>
    <div className="flex flex-wrap items-center justify-between gap-2">
      <h3 className="font-semibold text-heading">从生效版本 {policy.policy_version} 新建草稿</h3>
      <span className="sw-badge bg-canvas text-content">版本 {policy.policy_version}</span>
    </div>
    <fieldset className="space-y-5" disabled={write.pending}>
      <section aria-labelledby="policy-summary-title" className="space-y-3">
        <div className="space-y-1">
          <h3 id="policy-summary-title" className="font-semibold text-heading">当前生效设置</h3>
          <p className="sw-muted text-sm">当前生效版本 {policy.policy_version} 的关键参数；下方可按分组一次性调整草稿。</p>
        </div>
        <dl className="grid gap-2 sm:grid-cols-3 lg:grid-cols-5">
          {summaryItems.map((item) => <div key={item.label} className="rounded-xl border border-line bg-code px-3 py-2.5">
            <dt className="sw-muted text-xs">{item.label}</dt>
            <dd className="mt-0.5 font-semibold text-heading">{item.value}</dd>
          </div>)}
        </dl>
        <nav aria-label="政策表单导航" className="flex flex-wrap items-center gap-2 rounded-xl border border-line bg-code px-3 py-2">
          {sectionLinks.map((section) => <a key={section.id} href={`#${section.id}`} className="sw-link px-2 py-1 text-sm">{section.title}</a>)}
        </nav>
      </section>
      <div className="grid gap-4 lg:grid-cols-2 lg:items-start">
        <fieldset id="policy-booking" aria-labelledby="policy-booking-title" className="space-y-4 rounded-xl border border-line bg-code p-4 sm:p-5">
          <div className="space-y-1 border-b border-line pb-3">
            <h3 id="policy-booking-title" className="text-base font-semibold text-heading">预约与签到规则</h3>
            <p className="sw-muted text-sm">设置签到宽限期，以及高峰期座位轮换的间隔。</p>
          </div>
          <div className="grid gap-3 sm:grid-cols-2">
            {renderNumericField('grace_period_minutes')}
            {renderNumericField('peak_rotation_interval_minutes')}
          </div>
        </fieldset>
        <fieldset id="policy-duration" aria-labelledby="policy-duration-title" className="space-y-4 rounded-xl border border-line bg-code p-4 sm:p-5">
          <div className="space-y-1 border-b border-line pb-3">
            <h3 id="policy-duration-title" className="text-base font-semibold text-heading">预约时长与候补</h3>
            <p className="sw-muted text-sm">设置单次和当日时长上限、超额预约比例，以及候补队列容量与确认时限。</p>
          </div>
          <div className="grid gap-3 sm:grid-cols-2">
            <label className="sw-field">单次时长上限（分钟）<input name="single" type="number" min="30" step="30" required defaultValue={initialParams.max_booking_minutes?.single} /></label>
            <label className="sw-field">当日时长上限（分钟）<input name="daily" type="number" min="30" step="30" required defaultValue={initialParams.max_booking_minutes?.daily} /></label>
            {renderNumericField('oversell_ratio_max')}
            {renderNumericField('waitlist_capacity_per_slot')}
            {renderNumericField('waitlist_confirm_timeout_minutes')}
          </div>
        </fieldset>
        <fieldset id="policy-credit" aria-labelledby="policy-credit-title" className="space-y-4 rounded-xl border border-line bg-code p-4 sm:p-5">
          <div className="space-y-1 border-b border-line pb-3">
            <h3 id="policy-credit-title" className="text-base font-semibold text-heading">信用优先预约</h3>
            <p className="sw-muted text-sm">设置预约所需最低信用分；信用达到档位门槛后可提前预约对应小时数。</p>
          </div>
          <div className="grid gap-3 sm:grid-cols-2">
            {renderNumericField('credit_threshold')}
          </div>
          <div className="space-y-3 border-t border-line pt-3">
            <p className="sw-muted text-sm">例如信用达到95分，可提前72小时预约。</p>
            {tierRows.map(({ id, min_score, advance_booking_hours }, index) => <div key={id} className="grid gap-2 sm:grid-cols-[minmax(0,1fr)_minmax(0,1fr)_auto]">
              <label className="sw-field">第 {index + 1} 档：信用达到（分）<input name={`score-${id}`} type="number" min="0" max="100" required step="1" defaultValue={min_score} /></label>
              <label className="sw-field">第 {index + 1} 档：可提前预约（小时）<input name={`hours-${id}`} type="number" min="0" required step="1" defaultValue={advance_booking_hours} /></label>
              <button className="sw-button w-fit self-end" type="button" onClick={() => { setTierRows((rows) => rows.filter((row) => row.id !== id)); edit() }}>移除第 {index + 1} 档</button>
            </div>)}
            <button className="sw-button" type="button" onClick={() => { setTierRows((rows) => [...rows, { id: crypto.randomUUID(), min_score: 0, advance_booking_hours: 0 }]); edit() }}>添加优先级</button>
          </div>
        </fieldset>
        <fieldset id="policy-scoring" aria-labelledby="policy-scoring-title" className="space-y-4 rounded-xl border border-line bg-code p-4 sm:p-5">
          <div className="space-y-1 border-b border-line pb-3">
            <h3 id="policy-scoring-title" className="text-base font-semibold text-heading">计分规则</h3>
            <p className="sw-muted text-sm">负数扣分，正数加分，0 表示不计分。</p>
          </div>
          {!rules.length && <p>暂无可配置计分规则。</p>}
          <div className="grid gap-3 sm:grid-cols-2">
            {rules.map((rule, index) => <label className="sw-field" key={rule.code}>{rule.description}（分）
              <input name={`rule-${index}`} type="number" step="1" required defaultValue={rule.delta} /></label>)}
          </div>
        </fieldset>
        <fieldset id="policy-draft" aria-labelledby="policy-draft-title" className="space-y-4 rounded-xl border border-line bg-code p-4 sm:col-span-full sm:p-5">
          <div className="space-y-1 border-b border-line pb-3">
            <h3 id="policy-draft-title" className="text-base font-semibold text-heading">草稿与保存</h3>
            <p className="sw-muted text-sm">所有调整一次性保存为草稿；草稿需激活后才会生效。</p>
          </div>
          <div className="grid gap-3 sm:grid-cols-[minmax(0,1fr)_auto] sm:items-end">
            <label className="sw-field">草稿变更理由<input name="reason" required /></label>
            <button className="sw-primary sm:mb-0.5">{write.pending ? '保存中…' : '保存为草稿'}</button>
          </div>
        </fieldset>
      </div>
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
        <p>暂未读取到完整政策参数，暂时无法新建草稿。</p>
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
        <ul className="space-y-2">{versions.data.items.map((item) => <li className="flex flex-wrap items-center justify-between gap-2 border-t border-line pt-2" key={item.policy_version}>
          <div className="flex min-w-0 flex-wrap items-center gap-x-3 gap-y-1">
            <span className="font-medium text-heading">版本 {item.policy_version}</span>
            <span className="text-sm">状态：{statusLabel[item.status]}</span>
            {item.effective_at && <span className="sw-muted text-sm">生效时间：{displayTime(item.effective_at)}</span>}
            {item.reason && <span className="sw-muted text-sm">变更理由：{item.reason}</span>}
          </div>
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
