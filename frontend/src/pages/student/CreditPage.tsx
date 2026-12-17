import { useCallback, useState, type FormEvent } from 'react'
import { apiGet, apiPost } from '../../api/client'
import type { components } from '../../api/schema'
import { authOptions } from '../../auth/session'
import AppealLookup from '../AppealLookup'
import { appealReasons, appealStatuses, creditReasons } from '../appealLabels'
import Pagination from '../Pagination'
import RequestError from '../RequestError'
import { useQuery, useWrite } from '../requestState'
import { displayTime } from '../time'

type Entry = components['schemas']['CreditLedgerEntry']
type Reason = components['schemas']['AppealReasonType']
function AppealForm({ entry, created }: { entry: Entry; created: (id: string) => void }) {
  const [validation, setValidation] = useState('')
  const write = useWrite()
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const fields = new FormData(event.currentTarget)
    const reason = fields.get('reason')
    const description = String(fields.get('description')).trim()
    if (typeof reason !== 'string' || !Object.hasOwn(appealReasons, reason) || !description) return setValidation('请选择原因并说明情况。')
    const appeal = await write.run((idempotencyKey, signal) => apiPost('/appeals', {
      ledger_entry_id: entry.id, reason_type: reason as Reason, description,
    }, { ...authOptions(signal), idempotencyKey }))
    if (appeal) created(appeal.id)
  }
  return <form className="space-y-2" onSubmit={submit} onChange={() => { write.edited(); setValidation('') }}>
    <fieldset className="space-y-2" disabled={write.pending}>
      <label className="sw-field">申诉原因<select name="reason" required><option value="">请选择</option>{Object.entries(appealReasons).map(([key, label]) => <option key={key} value={key}>{label}</option>)}</select></label>
      <p className="sw-muted text-sm">提示：若按时到馆但系统未记录，请选择‘系统错误’并注明到馆时间与座位号。</p>
      <label className="sw-field">情况说明<textarea name="description" required rows={3} /></label>
      <p>请说明当时的具体情况，提交后可在本页‘我的申诉’查看处理进度与处理结果。</p>
      <button className="sw-primary">{write.pending ? '提交中…' : '提交申诉'}</button>
    </fieldset>
    {validation && <p className="sw-error" role="alert">{validation}</p>}
    <RequestError error={write.error} />
  </form>
}

const loadAccount = (signal: AbortSignal) => apiGet('/credit/account', authOptions(signal))
const loadRules = (signal: AbortSignal) => apiGet('/credit/rules', authOptions(signal))
async function loadPolicy(signal: AbortSignal) {
  const policy = await apiGet('/policies/current', authOptions(signal))
  const threshold = policy.public_params?.credit_threshold
  if (threshold === undefined || !Number.isSafeInteger(threshold) || threshold < 0 || threshold > 100) throw new Error('预约规则读取失败，请重试。')
  return policy
}
export default function CreditPage() {
  const [ledgerPage, setLedgerPage] = useState(0)
  const [appealPage, setAppealPage] = useState(0)
  const [revision, setRevision] = useState(0)
  const [editing, setEditing] = useState('')
  const [selected, setSelected] = useState('')
  const [notice, setNotice] = useState('')
  const reload = () => setRevision((value) => value + 1)
  const account = useQuery(loadAccount, revision)
  const policy = useQuery(loadPolicy, revision)
  const params = 'data' in policy ? policy.data.public_params : undefined
  const threshold = params?.credit_threshold
  const rules = useQuery(loadRules, revision)
  const loadLedger = useCallback((signal: AbortSignal) => apiGet('/credit/ledger', { ...authOptions(signal), query: { page: String(ledgerPage) } }), [ledgerPage])
  const loadAppeals = useCallback((signal: AbortSignal) => apiGet('/appeals', { ...authOptions(signal), query: { page: String(appealPage) } }), [appealPage])
  const ledger = useQuery(loadLedger, revision)
  const appeals = useQuery(loadAppeals, revision)
  return <>
    <section className="sw-card">
      <h2 className="sw-title">信用账户</h2>
      {account.loading ? <p role="status">正在读取信用分…</p> : 'error' in account ? <RequestError error={account.error} retry={reload} /> :
        <><p className="text-2xl text-heading">信用分：<strong>{account.data.score}</strong> / 100</p>
          <p className="sw-muted text-sm">更新于 {displayTime(account.data.updated_at)}</p></>}
      {policy.loading ? <p role="status">正在读取预约门槛与计分规则…</p> : 'error' in policy ? <RequestError error={policy.error} retry={reload} /> : <>
        {threshold != null && <p>当前预约门槛：{threshold} 分（低于 {threshold} 分将暂停预约资格）</p>}
      </>}
    </section>
    <section className="sw-card" id="credit-rules">
      <h2 className="sw-title">计分规则与申诉</h2>
      <p>初始100分，加上最近180天的加减分，显示范围为0–100分。满分时奖励仍入账，可抵扣窗口内后续扣分。</p>
      {rules.loading ? <p role="status">正在读取计分规则…</p> : 'error' in rules ? <RequestError error={rules.error} retry={reload} /> :
        <ul className="space-y-2">{rules.data.items.map((rule) => <li key={rule.code}>{rule.description}：{rule.delta > 0 ? '+' : ''}{rule.delta} 分</li>)}</ul>}
      <h3 className="font-semibold text-heading">如何申诉</h3>
      <p>对扣分有疑问？在下方找到对应记录，点击“对此记录申诉”，填写原因和情况说明；处理进度在“我的申诉”查看。</p>
      <a className="sw-link" href="#credit-ledger">查看扣分记录并申诉</a>
    </section>
    <section className="sw-card" id="credit-ledger">
      <h2 className="sw-title">计分记录</h2>
      {ledger.loading ? <p role="status">正在读取计分记录…</p> : 'error' in ledger ? <RequestError error={ledger.error} retry={reload} /> : <>
        {!ledger.data.items.length && <p>暂无计分记录。</p>}
        {ledger.data.items.map((entry) => <article className="space-y-2 border-t border-line py-3" key={entry.id}>
          <h3 className="font-semibold text-heading">{entry.reversal_of ? creditReasons.APPEAL_REVERSAL : creditReasons[entry.reason_code] || '信用分调整'} · {entry.delta > 0 ? '+' : ''}{entry.delta} 分</h3>
          {entry.description && <p className="sw-muted text-sm">{entry.description}</p>}
          <p className="sw-muted text-sm">{displayTime(entry.occurred_at)} · 结算后 {entry.score_after} 分</p>
          {entry.reversal_of && <p className="sw-muted text-sm">本次为申诉通过后退还的分值。</p>}
          {entry.appealable && (editing === entry.id ? <AppealForm entry={entry} created={(id) => {
            setEditing(''); setAppealPage(0); setSelected(id); setNotice('申诉已提交，可在我的申诉查看处理结果。'); reload()
          }} /> : <button type="button" className="sw-button" disabled={Boolean(editing)} onClick={() => setEditing(entry.id)}>对此记录申诉</button>)}
          {editing === entry.id && <button type="button" className="sw-button" onClick={() => setEditing('')}>关闭申诉表单</button>}
        </article>)}
        <Pagination {...ledger.data} change={(page) => { setEditing(''); setLedgerPage(page) }} />
      </>}
    </section>
    <section className="sw-card">
      <h2 className="sw-title">我的申诉</h2>
      {notice && <p role="status">{notice}</p>}
      {appeals.loading ? <p role="status">正在读取申诉记录…</p> : 'error' in appeals ? <RequestError error={appeals.error} retry={reload} /> : <>
        {!appeals.data.items.length && <p>暂无申诉记录。</p>}
        {appeals.data.items.map((item) => <article className="space-y-2 border-t border-line py-3" key={item.id}>
          {selected === item.id ? <AppealLookup id={item.id} /> : <>
            <h3 className="font-semibold text-heading">{appealReasons[item.reason_type]}申诉 · {appealStatuses[item.status]} · 提交于 {displayTime(item.created_at)}</h3>
            <p className="line-clamp-2">{item.description}</p>
          </>}
          <button type="button" className="sw-button" aria-expanded={selected === item.id} onClick={() => setSelected(selected === item.id ? '' : item.id)}>{selected === item.id ? '收起申诉详情' : '查看申诉详情'}</button>
        </article>)}
        <Pagination {...appeals.data} change={(page) => { setSelected(''); setAppealPage(page) }} />
      </>}
    </section>
  </>
}
