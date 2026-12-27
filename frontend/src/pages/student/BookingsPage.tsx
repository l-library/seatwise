import { AlertTriangle, CalendarDays, Check, Circle, Clock3, Hourglass, LogOut, MapPin, Pause, RotateCcw, ScanLine, X } from 'lucide-react'
import { useCallback, useEffect, useState, type FormEvent } from 'react'
import { Link } from 'react-router'
import { apiGet, apiPost } from '../../api/client'
import type { components } from '../../api/schema'
import { authOptions } from '../../auth/session'
import { creditReasons } from '../appealLabels'
import Pagination from '../Pagination'
import RequestError from '../RequestError'
import { useQuery, useWrite } from '../requestState'
import { displayClock, displayDate } from '../time'
import QrScanner from './QrScanner'
import WaitlistSection from './WaitlistSection'

type Booking = components['schemas']['Booking']
type CreditEntry = NonNullable<Booking['credit_entries']>[number]
type Action = 'check-in' | 'away' | 'return' | 'release' | 'cancel'
type CheckInCredential = { seat_code: string } | { qr_token: string }
const states: Record<Booking['state'], string> = {
  PENDING_CHECKIN: '待签到', IN_USE: '使用中', AWAY: '暂离', FINISHED: '已结束', NO_SHOW: '爽约', CANCELLED: '已取消',
}
const settle: Record<NonNullable<Booking['settle_reason']>, string> = {
  CHECK_OUT: '本人主动离座', SESSION_END: '预约时段结束，系统释放', AWAY_TIMEOUT: '暂离超时，系统释放',
  NO_SHOW: '超过签到宽限期，系统释放', FORCED_RELEASE: '管理员强制释放', USER_CANCEL: '本人取消预约',
}

function creditSummary(entry: CreditEntry) {
  if (entry.reversed) {
    if (entry.delta < 0) return `已纠正，退回 ${Math.abs(entry.delta)} 分`
    if (entry.delta > 0) return `已纠正，扣回 ${entry.delta} 分`
    return '已纠正'
  }
  if (entry.delta > 0) {
    const reason = creditReasons[entry.reason_code]
    return `本次计分：${reason ? `${reason} ` : ''}+${entry.delta} 分`
  }
  if (entry.delta === 0) return '本次计分：无加减分'
  return `本次计分：${creditReasons[entry.reason_code] ?? '信用分调整'} ${entry.delta} 分`
}

function BookingCard({ initial, clock }: { initial: Booking; clock: number }) {
  const [booking, setBooking] = useState(initial)
  const [code, setCode] = useState('')
  const [invalid, setInvalid] = useState(false)
  const write = useWrite()
  const [lastAction, setLastAction] = useState<Action>()
  const [scanning, setScanning] = useState(false)
  const creditEntries = booking.credit_entries ?? []
  const beforeStart = clock < Date.parse(booking.slot.start)

  async function act(action: Action, credential?: CheckInCredential): Promise<boolean> {
    if (write.pending) return false
    if (lastAction !== action) { setLastAction(action); write.edited() }
    const updated = await write.run((idempotencyKey, signal) => {
      const options = { ...authOptions(signal), pathParams: { booking_id: booking.id }, idempotencyKey }
      return action === 'check-in' ? apiPost('/bookings/{booking_id}/check-in', credential ?? { seat_code: '' }, options)
        : apiPost(`/bookings/{booking_id}/${action}`, undefined, options)
    })
    if (updated) {
      setBooking(updated)
      try {
        const refreshed = await apiGet('/bookings/{booking_id}', { ...authOptions(), pathParams: { booking_id: booking.id } })
        if (refreshed && refreshed.id === booking.id) setBooking(refreshed)
      } catch {
        // 计分信息已随操作响应返回；刷新失败时保留当前卡片内容。
      }
      return true
    }
    return false
  }

  function checkIn(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (Date.now() < Date.parse(booking.slot.start)) return
    if (!code.trim()) return setInvalid(true)
    void act('check-in', { seat_code: code.trim() })
  }

  function openScanner() {
    setInvalid(false)
    write.edited()
    if (lastAction === 'check-in') setLastAction(undefined)
    setScanning(true)
  }

  function closeScanner() {
    setScanning(false)
    if (lastAction === 'check-in') { setLastAction(undefined); write.edited() }
  }

  async function scanCheckIn(token: string): Promise<boolean> {
    write.edited()
    setLastAction('check-in')
    const ok = await act('check-in', { qr_token: token })
    if (ok) setScanning(false)
    return ok
  }

  const StateIcon = booking.state === 'PENDING_CHECKIN' ? Clock3 : booking.state === 'IN_USE' ? Circle
    : booking.state === 'AWAY' ? Pause : booking.state === 'NO_SHOW' ? AlertTriangle : booking.state === 'CANCELLED' ? X : Check

  return <article className="sw-card sw-booking-card" data-state={booking.state}>
    <div className="flex flex-wrap items-center justify-between gap-3">
      <h3 className="flex min-w-0 items-start gap-2 text-base font-semibold break-words text-heading"><MapPin aria-hidden="true" size={21} className="mt-0.5 shrink-0 sw-muted" /><span>{booking.zone.name} {booking.seat.label}</span></h3>
      <span role="status" className="sw-badge" data-state={booking.state}><StateIcon aria-hidden="true" size={17} />{states[booking.state] ?? '处理中'}</span>
    </div>
    <div className="sw-muted flex flex-wrap gap-x-5 gap-y-2 text-sm">
      <span className="inline-flex items-center gap-2"><CalendarDays aria-hidden="true" size={19} />{displayDate(booking.slot.start)}</span>
      <span className="inline-flex items-center gap-2"><Clock3 aria-hidden="true" size={19} />{displayClock(booking.slot.start)} – {displayDate(booking.slot.start) !== displayDate(booking.slot.end) && `${displayDate(booking.slot.end)} `}{displayClock(booking.slot.end)}</span>
      <span className="inline-flex items-center gap-2"><Hourglass aria-hidden="true" size={19} />{(Date.parse(booking.slot.end) - Date.parse(booking.slot.start)) / 60_000} 分钟</span>
    </div>
    {booking.state === 'IN_USE' && <p className="sw-muted text-sm">已完成签到，预约使用中；区域签到不代表系统确认已物理落座。</p>}
    {booking.check_in_deadline && booking.state === 'PENDING_CHECKIN' && <p className="flex w-fit items-center gap-2 rounded-lg border border-amber-300 bg-amber-50 px-3 py-2 text-xs text-amber-900"><AlertTriangle aria-hidden="true" size={18} className="shrink-0" />签到窗口：{displayClock(booking.slot.start)} – {displayDate(booking.slot.start) !== displayDate(booking.check_in_deadline) && '次日 '}{displayClock(booking.check_in_deadline)}（逾期未签到将自动释放并按爽约规则计分）</p>}
    {booking.release_reason && <p className="sw-muted text-sm">管理员强制释放：{booking.release_reason}</p>}
    <section className="space-y-2 rounded-lg border border-line bg-code p-3 text-sm" aria-label="本次计分">
      <h4 className="font-semibold text-heading">本次计分</h4>
      {creditEntries.length === 0 ? <p className="sw-muted">本次计分：无加减分</p> :
        <ul className="space-y-2">{creditEntries.map((entry) => <li key={entry.id} className="flex flex-wrap items-center gap-x-3 gap-y-1">
          <span className="font-medium text-heading">{creditSummary(entry)}</span>
          {!entry.reversed && entry.appeal_status === 'OPEN' && <span>{entry.delta < 0 ? '该扣分正在申诉' : '该计分正在申诉'}</span>}
          {!entry.reversed && entry.appeal_status === 'REJECTED' && <span>申诉未通过</span>}
          {!entry.reversed && entry.appeal_status === 'REVERSED' && <span>申诉已通过</span>}
          {entry.appealable && !entry.reversed && !entry.appeal_status && <Link className="sw-link" to={`/student/credit?entry=${encodeURIComponent(entry.id)}&appeal=1#credit-ledger`}>对此记录申诉</Link>}
        </li>)}</ul>}
    </section>
    {booking.settle_reason && <details className="rounded-lg bg-code p-3 text-sm">
      <summary>查看结束原因</summary>
      <div className="mt-2 space-y-1">
        <p>{settle[booking.settle_reason] ?? '已释放'}</p>
        <p><Link className="sw-link" to="/student/credit">查看信用记录与计分依据</Link></p>
      </div>
    </details>}
    {booking.state === 'PENDING_CHECKIN' && beforeStart && <p>将于 {displayDate(booking.slot.start) !== displayDate(new Date(clock).toISOString()) && `${displayDate(booking.slot.start)} `}{displayClock(booking.slot.start)} 开放签到</p>}
    {booking.actions.can_check_in && <>
      <section className="sw-confirm space-y-3 rounded-lg border p-3 sm:p-4" aria-labelledby={`check-in-scan-${booking.id}`}>
        <div className="flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
          <div className="min-w-0 space-y-1">
            <h4 id={`check-in-scan-${booking.id}`} className="flex items-center gap-2 font-semibold text-heading"><ScanLine aria-hidden="true" size={18} />扫码签到</h4>
            <p className="sw-muted text-xs">扫描预约区域签到设备上的二维码完成区域签到，不检测是否已物理落座。</p>
          </div>
          <button type="button" className="sw-primary min-h-12 w-full shrink-0 sm:w-auto" disabled={write.pending || beforeStart} onClick={openScanner}><ScanLine aria-hidden="true" size={18} />扫码签到</button>
        </div>
        {scanning && <QrScanner pending={write.pending} error={lastAction === 'check-in' ? write.error : undefined} onDetected={scanCheckIn} onClose={closeScanner} zoneLabel={`${booking.zone.name} ${booking.seat.label}`} />}
      </section>
      <form className="space-y-3 rounded-lg border border-line bg-code p-3 sm:p-4" onSubmit={checkIn}>
        <div className="flex flex-col items-stretch gap-2 sm:flex-row sm:items-end">
          <label className="sw-field flex-1"><span className="flex items-center gap-2 text-heading"><ScanLine aria-hidden="true" size={18} />现场座位码</span>
            <input required placeholder="输入或粘贴现场座位码" value={code} autoComplete="off" disabled={write.pending || beforeStart} onChange={(event) => {
              setCode(event.target.value); setInvalid(false); write.edited()
            }} />
          </label>
          <button type="submit" className="sw-button min-h-11 shrink-0" disabled={write.pending || beforeStart}><Check aria-hidden="true" size={18} />签到</button>
        </div>
        <p className="sw-muted text-xs">无法扫码时，可输入现场座位码完成签到。</p>
        {invalid && <p role="alert" className="sw-error">请输入现场座位码。</p>}
        {lastAction === 'check-in' && !scanning && <RequestError error={write.error} />}
      </form>
    </>}
    <div className="flex flex-wrap gap-2">
      {booking.actions.can_away && <button type="button" className="sw-button" disabled={write.pending} onClick={() => act('away')}><Pause aria-hidden="true" size={18} />暂离</button>}
      {booking.state === 'AWAY' && <button type="button" className="sw-button" disabled={write.pending} onClick={() => act('return')}><RotateCcw aria-hidden="true" size={18} />返回座位</button>}
      {booking.actions.can_release && <button type="button" className="sw-primary" disabled={write.pending} onClick={() => act('release')}><LogOut aria-hidden="true" size={18} />主动离座</button>}
      {booking.actions.can_cancel && <button type="button" className="sw-button" disabled={write.pending} onClick={() => act('cancel')}><X aria-hidden="true" size={18} />取消预约</button>}
    </div>
    {write.pending && <p role="status">正在处理预约操作…</p>}
    {lastAction !== 'check-in' && <RequestError error={write.error} />}
  </article>
}

export default function BookingsPage() {
  const [clock, setClock] = useState(Date.now)
  useEffect(() => {
    const timer = window.setInterval(() => setClock(Date.now()), 1_000)
    return () => window.clearInterval(timer)
  }, [])
  const [page, setPage] = useState(0)
  const [revision, setRevision] = useState(0)
  const load = useCallback((signal: AbortSignal) => apiGet('/bookings', { ...authOptions(signal), query: { page: String(page), size: '20' } }), [page])
  const result = useQuery(load, revision)
  return <section className="space-y-5">
    <div className="flex flex-wrap items-baseline gap-x-6 gap-y-1">
      <h2 className="sw-title">我的预约</h2>
      {!result.loading && 'data' in result && <p className="sw-muted text-xs">共 {result.data.total} 条预约，本页 {result.data.items.length} 条</p>}
    </div>
    {result.loading ? <p role="status">正在读取预约…</p> : 'error' in result ?
      <RequestError error={result.error} retry={() => setRevision((value) => value + 1)} /> : <>
        {result.data.items.length === 0 && <p className="sw-card py-10 text-center">暂无预约。<Link className="sw-link" to="/student">去找座</Link></p>}
        {result.data.items.map((booking) => <BookingCard key={booking.id} initial={booking} clock={clock} />)}
        <Pagination {...result.data} change={setPage} />
      </>}
    <WaitlistSection onBookingsChanged={() => setRevision((value) => value + 1)} />
  </section>
}
