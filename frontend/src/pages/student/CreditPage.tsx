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
      <label className="sw-field">情况说明<textarea name="description" required rows={3} /></label>
      <p>请说明当时的具体情况，提交后可在本页‘我的申诉’查看处理进度与裁决结果。</p>
      <button className="sw-primary">{write.pending ? '提交中…' : '提交申诉'}</button>
    </fieldset>
    {validation && <p className="sw-error" role="alert">{validation}</p>}
    <RequestError error={write.error} />
  </form>
}

const loadAccount = (signal: AbortSignal) => apiGet('/credit/account', authOptions(signal))
export default function CreditPage() {
  const [ledgerPage, setLedgerPage] = useState(0)
  const [appealPage, setAppealPage] = useState(0)
  const [revision, setRevision] = useState(0)
  const [editing, setEditing] = useState('')
  const [selected, setSelected] = useState('')
  const [notice, setNotice] = useState('')
  const reload = () => setRevision((value) => value + 1)
  const account = useQuery(loadAccount, revision)
  const loadLedger = useCallback((signal: AbortSignal) => apiGet('/credit/ledger', { ...authOptions(signal), query: { page: String(ledgerPage) } }), [ledgerPage])
  const loadAppeals = useCallback((signal: AbortSignal) => apiGet('/appeals', { ...authOptions(signal), query: { page: String(appealPage) } }), [appealPage])
  const ledger = useQuery(loadLedger, revision)
  const appeals = useQuery(loadAppeals, revision)
  return <>
    <section className="sw-card">
      <h2 className="sw-title">信用账户</h2>
      {account.loading ? <p role="status">正在读取信用分…</p> : 'error' in account ? <RequestError error={account.error} retry={reload} /> :
        <p>信用分：<strong>{account.data.score}</strong> / 100 · 统计窗口 {account.data.window_days} 天 · 更新于 {displayTime(account.data.updated_at)}</p>}
      <p>按时签到与主动离座可保持良好信用；多次爽约或暂离超时将扣减信用分并影响后续预约资格。</p>
    </section>
    <section className="sw-card">
      <h2 className="sw-title">计分记录</h2>
      {ledger.loading ? <p role="status">正在读取账本…</p> : 'error' in ledger ? <RequestError error={ledger.error} retry={reload} /> : <>
        {!ledger.data.items.length && <p>暂无计分记录。</p>}
        {ledger.data.items.map((entry) => <article className="space-y-2 border-t border-line py-3" key={entry.id}>
          <h3 className="font-semibold text-heading">{entry.delta > 0 ? '+' : ''}{entry.delta} 分 · {entry.description || creditReasons[entry.reason_code] || '信用分调整'} · {displayTime(entry.occurred_at)}</h3>
          <details><summary>查看{entry.delta < 0 ? '扣分' : '计分'}明细</summary>
            <p>结算后 {entry.score_after} 分</p>
            {entry.policy_version != null && <p>政策版本：{entry.policy_version}</p>}
            {entry.reversal_of && <p>本次为申诉通过后退还的分值。</p>}
          </details>
          {entry.appealable && (editing === entry.id ? <AppealForm entry={entry} created={(id) => {
            setEditing(''); setAppealPage(0); setSelected(id); setNotice('申诉已提交，可在我的申诉查看裁决。'); reload()
          }} /> : <button type="button" className="sw-button" disabled={Boolean(editing)} onClick={() => setEditing(entry.id)}>对此记录申诉</button>)}
          {editing === entry.id && <button type="button" className="sw-button" onClick={() => setEditing('')}>关闭申诉表单</button>}
        </article>)}
        <Pagination {...ledger.data} change={(page) => { setEditing(''); setLedgerPage(page) }} />
      </>}
    </section>
    <section className="sw-card">
      <h2 className="sw-title">我的申诉</h2>
      {notice && <p role="status">{notice}</p>}
      {appeals.loading ? <p role="status">正在读取工单…</p> : 'error' in appeals ? <RequestError error={appeals.error} retry={reload} /> : <>
        {!appeals.data.items.length && <p>暂无申诉工单。</p>}
        {appeals.data.items.map((item) => <article className="space-y-2 border-t border-line py-3" key={item.id}>
          <h3 className="font-semibold text-heading">{appealReasons[item.reason_type]}申诉 · {appealStatuses[item.status]} · 提交于 {displayTime(item.created_at)}</h3>
          <p className="line-clamp-2">{item.description}</p>
          <button type="button" className="sw-button" aria-expanded={selected === item.id} onClick={() => setSelected(selected === item.id ? '' : item.id)}>{selected === item.id ? '收起申诉详情' : '查看申诉详情'}</button>
          {selected === item.id && <AppealLookup id={item.id} />}
        </article>)}
        <Pagination {...appeals.data} change={(page) => { setSelected(''); setAppealPage(page) }} />
      </>}
    </section>
  </>
}
