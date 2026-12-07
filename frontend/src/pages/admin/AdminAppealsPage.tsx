import { useCallback, useState, type FormEvent } from 'react'
import { apiGet, apiPost } from '../../api/client'
import type { components } from '../../api/schema'
import { authOptions } from '../../auth/session'
import AppealDetails from '../AppealDetails'
import AppealLookup from '../AppealLookup'
import { appealStatuses } from '../appealLabels'
import Pagination from '../Pagination'
import RequestError from '../RequestError'
import { useQuery, useWrite } from '../requestState'
import { displayTime } from '../time'

type Appeal = components['schemas']['Appeal']
const templates = {
  REVERSE: '已核实申诉事实，撤销该次扣分并追加冲正记录。',
  REJECT: '已核对原始事实及当时适用规则，维持本次计分。',
}

function Decision({ appeal, closed }: { appeal: Appeal; closed: (result: Appeal) => void }) {
  const [decision, setDecision] = useState<keyof typeof templates>('REVERSE')
  const [reply, setReply] = useState('')
  const [confirmed, setConfirmed] = useState(false)
  const [validation, setValidation] = useState('')
  const write = useWrite()
  function edit() { setValidation(''); write.edited() }
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!reply.trim() || !confirmed) return setValidation('请填写裁决回复并确认。')
    const updated = await write.run((idempotencyKey, signal) => apiPost('/admin/appeals/{appeal_id}/decision', {
      decision, reply: reply.trim(), confirm: true,
    }, { ...authOptions(signal), pathParams: { appeal_id: appeal.id }, idempotencyKey }))
    if (updated) closed({ ...updated, evidence: appeal.evidence })
  }
  return <>
    <AppealDetails appeal={appeal} />
    {appeal.status === 'OPEN' && <form className="space-y-2" onSubmit={submit}>
      <fieldset className="space-y-2" disabled={write.pending}>
        <label className="sw-field">裁决<select value={decision} onChange={(event) => {
          setDecision(event.target.value === 'REJECT' ? 'REJECT' : 'REVERSE'); setConfirmed(false); edit()
        }}><option value="REVERSE">撤销扣分（追加冲正）</option><option value="REJECT">驳回申诉</option></select></label>
        <button type="button" className="sw-button" onClick={() => { setReply(templates[decision]); setConfirmed(false); edit() }}>填入回复模板</button>
        <label className="sw-field">裁决回复<textarea rows={3} required value={reply} onChange={(event) => { setReply(event.target.value); setConfirmed(false); edit() }} /></label>
        <label className="flex items-start gap-2"><input type="checkbox" className="mt-1" required checked={confirmed} onChange={(event) => { setConfirmed(event.target.checked); edit() }} />确认{decision === 'REVERSE' ? '撤销扣分并追加冲正记录' : '驳回申诉'}</label>
        <button className="sw-primary">{write.pending ? '提交中…' : '提交裁决'}</button>
      </fieldset>
      {validation && <p className="sw-error" role="alert">{validation}</p>}
      <RequestError error={write.error} />
    </form>}
  </>
}

export default function AdminAppealsPage() {
  const [status, setStatus] = useState('OPEN')
  const [page, setPage] = useState(0)
  const [revision, setRevision] = useState(0)
  const [selected, setSelected] = useState('')
  const [receipt, setReceipt] = useState<Appeal>()
  const load = useCallback((signal: AbortSignal) => apiGet('/admin/appeals', {
    ...authOptions(signal), query: { page: String(page), ...(status ? { status } : {}) },
  }), [page, status])
  const result = useQuery(load, revision)
  return <section className="space-y-3">
    <h2 className="sw-title">申诉处理</h2>
    <label className="sw-field max-w-xs">工单状态<select value={status} onChange={(event) => {
      setStatus(event.target.value); setPage(0); setSelected(''); setReceipt(undefined)
    }}><option value="">全部</option>{Object.entries(appealStatuses).map(([key, label]) => <option key={key} value={key}>{label}</option>)}</select></label>
    {receipt && <section className="sw-card"><p role="status">裁决已提交并留痕。</p><AppealDetails appeal={receipt} /></section>}
    {result.loading ? <p role="status">正在读取工单…</p> : 'error' in result ?
      <RequestError error={result.error} retry={() => setRevision((value) => value + 1)} /> : <>
        {!result.data.items.length && <p>暂无符合筛选条件的工单。</p>}
        {result.data.items.map((appeal) => <article key={appeal.id} className="sw-card">
          <p>{appeal.id} · {appealStatuses[appeal.status]} · {displayTime(appeal.created_at)}</p>
          <button type="button" className="sw-button" aria-expanded={selected === appeal.id} onClick={() => {
            setSelected(selected === appeal.id ? '' : appeal.id); setReceipt(undefined)
          }}>处理详情 {appeal.id}</button>
          {selected === appeal.id && <AppealLookup id={appeal.id}>{(item) => <Decision appeal={item} closed={(updated) => {
            setSelected(''); setReceipt(updated); setRevision((value) => value + 1)
          }} />}</AppealLookup>}
        </article>)}
        <Pagination {...result.data} change={(next) => { setSelected(''); setPage(next) }} />
      </>}
  </section>
}
