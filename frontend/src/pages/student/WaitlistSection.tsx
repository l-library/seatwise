import { useEffect, useState } from 'react'
import { apiDelete, apiGet, apiPost } from '../../api/client'
import type { components } from '../../api/schema'
import { authOptions } from '../../auth/session'
import RequestError from '../RequestError'
import { useWrite } from '../requestState'
import { displayClock, displayDate } from '../time'

type Entry = components['schemas']['WaitlistEntry']
const statusLabel: Record<Entry['status'], string> = {
  WAITING: '候补中', OFFERED: '待确认补位', CONFIRMED: '已确认', EXPIRED: '已过期', CANCELLED: '已取消',
}

function EntryCard({ entry, changed, confirmed }: { entry: Entry; changed: (success: boolean) => void; confirmed: () => void }) {
  const write = useWrite()
  const ends = displayDate(entry.slot.start) !== displayDate(entry.slot.end) && `${displayDate(entry.slot.end)} `
  async function act(action: 'confirm' | 'leave') {
    if (write.pending) return
    if (action === 'confirm') {
      const booking = await write.run((idempotencyKey, signal) => apiPost('/waitlist/{entry_id}/confirm', undefined, {
        ...authOptions(signal), pathParams: { entry_id: entry.id }, idempotencyKey,
      }))
      if (booking) confirmed()
      changed(Boolean(booking))
      return
    }
    const left = await write.run(async (idempotencyKey, signal) => {
      await apiDelete('/waitlist/{entry_id}', {
        ...authOptions(signal), pathParams: { entry_id: entry.id }, idempotencyKey,
      })
      return true
    })
    changed(Boolean(left))
  }
  return <article className="sw-card" aria-label={`${entry.zone.name}候补`}>
    <div className="flex flex-wrap items-center justify-between gap-3">
      <h3 className="text-base font-semibold text-heading">{entry.zone.name}</h3>
      <span role="status" className="sw-badge" data-state={entry.status}>{statusLabel[entry.status] ?? '候补'}</span>
    </div>
    <p className="mt-2 text-sm text-heading">{displayDate(entry.slot.start)} {displayClock(entry.slot.start)} – {ends}{displayClock(entry.slot.end)}</p>
    {entry.status === 'OFFERED' && entry.expires_at && <p className="mt-2 text-sm text-heading">请在 {displayDate(entry.expires_at)} {displayClock(entry.expires_at)} 前确认，逾期将顺延下一位。</p>}
    {(entry.status === 'WAITING' || entry.status === 'OFFERED') && <div className="mt-3 flex flex-wrap gap-2">
      {entry.status === 'OFFERED' && <button type="button" className="sw-primary" disabled={write.pending} onClick={() => act('confirm')}>{write.pending ? '正在确认…' : '确认补位'}</button>}
      <button type="button" className="sw-button" disabled={write.pending} onClick={() => act('leave')}>退出候补</button>
    </div>}
    <RequestError error={write.error} />
  </article>
}

export default function WaitlistSection({ onBookingsChanged }: { onBookingsChanged: () => void }) {
  const [revision, setRevision] = useState(0)
  const [notice, setNotice] = useState('')
  const [result, setResult] = useState<{
    data?: components['schemas']['WaitlistPage']; error?: unknown
  }>({})
  useEffect(() => {
    let controller: AbortController | undefined
    let timer: number | undefined
    async function load() {
      const request = new AbortController()
      controller = request
      try {
        const data = await apiGet('/waitlist', {
          ...authOptions(request.signal), query: { page: '0', size: '20' },
        })
        for (let page = 1; page * 20 < data.total && !request.signal.aborted; page++) {
          const next = await apiGet('/waitlist', {
            ...authOptions(request.signal), query: { page: String(page), size: '20' },
          })
          data.items.push(...next.items)
          data.total = next.total
          if (next.items.length === 0) break
        }
        data.items = [...new Map(data.items.map((entry) => [entry.id, entry])).values()]
        if (!request.signal.aborted) setResult({ data })
      } catch (error) {
        if (!request.signal.aborted) setResult((previous) => ({ ...previous, error }))
      } finally {
        if (!request.signal.aborted) timer = window.setTimeout(load, 15_000)
      }
    }
    function stop() {
      window.clearTimeout(timer)
      controller?.abort()
    }
    function visibilityChanged() {
      stop()
      if (document.visibilityState === 'visible') void load()
    }
    document.addEventListener('visibilitychange', visibilityChanged)
    visibilityChanged()
    return () => { stop(); document.removeEventListener('visibilitychange', visibilityChanged) }
  }, [revision])
  const refresh = (success: boolean) => {
    setRevision((value) => value + 1)
    if (success) onBookingsChanged()
  }
  return <section className="space-y-4" aria-labelledby="waitlist-title">
    <div className="flex flex-wrap items-baseline gap-x-6 gap-y-1">
      <h2 id="waitlist-title" className="sw-title">我的候补</h2>
      {result.data && <p className="sw-muted text-xs">共 {result.data.total} 条</p>}
    </div>
    <p className="sw-muted text-sm">仅支持未来时段候补。本页可见时每 15 秒刷新获位提示；离开后不通知，请留意确认截止时间。</p>
    {notice && <p role="status" className="sw-card text-sm">{notice}</p>}
    <RequestError error={result.error} retry={() => setRevision((value) => value + 1)} />
    {!result.data && !result.error && <p role="status">正在读取候补…</p>}
    {result.data && <>
      {result.error && <p className="sw-muted text-sm">以下为上次读取结果，候补状态可能已变化。</p>}
      {result.data.items.length === 0 && <p className="sw-card text-sm sw-muted">暂无候补。未来满员时段可在找座页加入候补。</p>}
      {result.data.items.map((entry) => <EntryCard key={entry.id} entry={entry}
        changed={refresh} confirmed={() => setNotice('补位已确认，请到“我的预约”完成签到。')} />)}
    </>}
  </section>
}
