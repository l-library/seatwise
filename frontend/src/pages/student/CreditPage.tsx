import { useCallback, useState, type FormEvent } from 'react'
import { useLocation } from 'react-router'
import { apiGet, apiPost } from '../../api/client'
import type { components } from '../../api/schema'
import { authOptions } from '../../auth/session'
import AppealLookup from '../AppealLookup'
import { appealLabel, appealReasons, appealStatuses, creditReasons } from '../appealLabels'
import Pagination from '../Pagination'
import RequestError from '../RequestError'
import { useQuery, useWrite } from '../requestState'
import { displayTime } from '../time'

type Entry = components['schemas']['CreditLedgerEntry']
type Reason = components['schemas']['AppealReasonType']
type LinkLookup = { status: 'none' } | { status: 'found'; entry: Entry; page: number } | { status: 'missing' }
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
async function findLedgerEntry(target: string, signal: AbortSignal): Promise<LinkLookup> {
  let page = 0
  let totalPages = 1
  do {
    signal.throwIfAborted()
    const data = await apiGet('/credit/ledger', { ...authOptions(signal), query: { page: String(page) } })
    const entry = data.items.find((item) => item.id === target)
    if (entry) return { status: 'found', entry, page }
    totalPages = Math.ceil(data.total / data.size)
    page += 1
  } while (page < totalPages)
  return { status: 'missing' }
}
export default function CreditPage() {
  const [ledgerPage, setLedgerPage] = useState(0)
  const [appealPage, setAppealPage] = useState(0)
  const [revision, setRevision] = useState(0)
  const [editing, setEditing] = useState('')
  const [selected, setSelected] = useState('')
  const [notice, setNotice] = useState('')
  const [closedLink, setClosedLink] = useState('')
  const [pageOverride, setPageOverride] = useState<{ linkKey: string; page: number } | null>(null)
  const [linkRevision, setLinkRevision] = useState(0)
  const location = useLocation()
  const linkKey = `${location.search}${location.hash}`
  const linkQuery = new URLSearchParams(location.search)
  const linkTarget = linkQuery.get('entry')
  const linkActive = Boolean(linkTarget) && location.hash.includes('credit-ledger')
  const reload = () => setRevision((value) => value + 1)
  const retryLink = () => { setLinkRevision((value) => value + 1); reload() }
  const account = useQuery(loadAccount, revision)
  const policy = useQuery(loadPolicy, revision)
  const params = 'data' in policy ? policy.data.public_params : undefined
  const threshold = params?.credit_threshold
  const rules = useQuery(loadRules, revision)
  const resolveLink = useCallback((signal: AbortSignal) => {
    const target = new URLSearchParams(location.search).get('entry')
    if (!target || !linkActive) return Promise.resolve<LinkLookup>({ status: 'none' })
    return findLedgerEntry(target, signal)
  }, [linkActive, location.search])
  const link = useQuery(resolveLink, linkRevision)
  const linkResult = !link.loading && 'data' in link ? link.data : undefined
  const linkFound = linkResult?.status === 'found' ? linkResult : undefined
  const linkMissing = linkActive && linkResult?.status === 'missing'
  const locatingLink = linkActive && link.loading
  const overridePage = pageOverride?.linkKey === linkKey ? pageOverride.page : undefined
  const activePage = overridePage ?? linkFound?.page ?? ledgerPage
  const loadLedger = useCallback((signal: AbortSignal) => apiGet('/credit/ledger', { ...authOptions(signal), query: { page: String(activePage) } }), [activePage])
  const loadAppeals = useCallback((signal: AbortSignal) => apiGet('/appeals', { ...authOptions(signal), query: { page: String(appealPage) } }), [appealPage])
  const ledger = useQuery(loadLedger, revision)
  const appeals = useQuery(loadAppeals, revision)
  const shownLinkedEntry = linkActive && !ledger.loading && 'data' in ledger
    ? ledger.data.items.find((item) => item.id === linkTarget)
    : undefined
  const linkedEntry = linkActive ? (linkFound?.entry ?? shownLinkedEntry) : undefined
  const highlighted = shownLinkedEntry?.id ?? ''
  const activeEditing = editing || (linkedEntry && linkQuery.get('appeal') === '1'
    && linkedEntry.appealable && !linkedEntry.reversal_of && closedLink !== linkKey ? linkedEntry.id : '')
  const closeEditing = () => { setClosedLink(linkKey); setEditing('') }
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
      {locatingLink ? <p role="status">正在查找对应的计分记录…</p> : linkActive && 'error' in link ? <RequestError error={link.error} retry={retryLink} /> : <>
        {linkMissing && <p className="sw-error" role="alert">未找到对应的计分记录，请从下方记录中选择需要申诉的项目。</p>}
        {ledger.loading ? <p role="status">正在读取计分记录…</p> : 'error' in ledger ? <RequestError error={ledger.error} retry={reload} /> : <>
          {!ledger.data.items.length && <p>暂无计分记录。</p>}
          {ledger.data.items.map((entry) => <article
            className={`space-y-2 border-t border-line py-3 ${highlighted === entry.id ? 'rounded-lg bg-amber-50 px-3 ring-2 ring-amber-400' : ''}`}
            key={entry.id}
            data-highlighted={highlighted === entry.id ? 'true' : undefined}
            aria-current={highlighted === entry.id ? 'true' : undefined}>
            <h3 className="flex flex-wrap items-baseline justify-between gap-x-3 gap-y-1 font-semibold text-heading">
              <span>{entry.reversal_of ? creditReasons.APPEAL_REVERSAL : creditReasons[entry.reason_code] || '信用分调整'}</span>
              <span className="text-sm font-medium sw-muted">{entry.delta > 0 ? '+' : ''}{entry.delta} 分</span>
            </h3>
            {entry.description && <p className="sw-muted text-sm">{entry.description}</p>}
            <p className="flex flex-wrap gap-x-3 text-sm sw-muted"><span>{displayTime(entry.occurred_at)}</span><span>结算后 {entry.score_after} 分</span></p>
            {entry.reversal_of && <p className="sw-muted text-sm">本次为申诉通过后退还的分值。</p>}
            {entry.appealable && (activeEditing === entry.id ? <AppealForm entry={entry} created={(id) => {
              closeEditing(); setAppealPage(0); setSelected(id); setNotice('申诉已提交，可在我的申诉查看处理结果。'); reload()
            }} /> : <button type="button" className="sw-button" disabled={Boolean(activeEditing)} onClick={() => setEditing(entry.id)}>对此记录申诉</button>)}
            {activeEditing === entry.id && <button type="button" className="sw-button" onClick={closeEditing}>关闭申诉表单</button>}
          </article>)}
          <Pagination {...ledger.data} change={(page) => { closeEditing(); setPageOverride({ linkKey, page }); setLedgerPage(page) }} />
      </>}
      </>}
    </section>
    <section className="sw-card">
      <h2 className="sw-title">我的申诉</h2>
      {notice && <p role="status">{notice}</p>}
      {appeals.loading ? <p role="status">正在读取申诉记录…</p> : 'error' in appeals ? <RequestError error={appeals.error} retry={reload} /> : <>
        {!appeals.data.items.length && <p>暂无申诉记录。</p>}
        {appeals.data.items.map((item) => <article className="space-y-2 border-t border-line py-3" key={item.id}>
          {selected === item.id ? <AppealLookup id={item.id} /> : <>
            <div className="space-y-1">
              <p className="sw-muted text-xs font-medium">{appealLabel(item.id)}</p>
              <h3 className="flex flex-wrap gap-x-3 gap-y-1 font-semibold text-heading">
                <span>{appealReasons[item.reason_type]}申诉</span>{' '}
                <span>{appealStatuses[item.status]}</span>{' '}
                <span>提交于 {displayTime(item.created_at)}</span>
              </h3>
            </div>
            <p className="line-clamp-2">{item.description}</p>
          </>}
          <button type="button" className="sw-button" aria-expanded={selected === item.id} onClick={() => setSelected(selected === item.id ? '' : item.id)}>{selected === item.id ? '收起申诉详情' : '查看申诉详情'}</button>
        </article>)}
        <Pagination {...appeals.data} change={(page) => { setSelected(''); setAppealPage(page) }} />
      </>}
    </section>
  </>
}
