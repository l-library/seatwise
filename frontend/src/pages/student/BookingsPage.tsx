import { useCallback, useRef, useState, type FormEvent } from 'react'
import { Link } from 'react-router'
import { apiGet, apiPost } from '../../api/client'
import { demoEnabled } from '../../api/demo'
import type { components } from '../../api/schema'
import { authOptions } from '../../auth/session'
import Pagination from '../Pagination'
import RequestError from '../RequestError'
import { useQuery, useWrite } from '../requestState'
import { displayTime } from '../time'

type Booking = components['schemas']['Booking']
type Action = 'check-in' | 'away' | 'return' | 'release' | 'cancel'
const states: Record<Booking['state'], string> = {
  PENDING_CHECKIN: '待签到', IN_USE: '使用中', AWAY: '暂离', COMPLETED: '已结束', NO_SHOW: '爽约', CANCELLED: '已取消',
}
const settle: Record<NonNullable<Booking['settle_reason']>, string> = {
  CHECK_OUT: '本人主动离座', SESSION_END: '预约时段结束，系统释放', AWAY_TIMEOUT: '暂离超时，系统释放',
  NO_SHOW: '超过签到宽限期，系统释放', FORCED_RELEASE: '管理员强制释放', USER_CANCEL: '本人取消预约',
}

function BookingCard({ initial }: { initial: Booking }) {
  const [booking, setBooking] = useState(initial)
  const [code, setCode] = useState('')
  const [invalid, setInvalid] = useState(false)
  const write = useWrite()
  const lastAction = useRef<Action | undefined>(undefined)

  async function act(action: Action, seatCode?: string) {
    if (write.pending) return
    if (lastAction.current !== action) { lastAction.current = action; write.edited() }
    const updated = await write.run((idempotencyKey, signal) => {
      const options = { ...authOptions(signal), pathParams: { booking_id: booking.id }, idempotencyKey }
      return action === 'check-in' ? apiPost('/bookings/{booking_id}/check-in', { seat_code: seatCode ?? '' }, options)
        : apiPost(`/bookings/{booking_id}/${action}`, undefined, options)
    })
    if (updated) setBooking(updated)
  }

  function checkIn(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!code.trim()) return setInvalid(true)
    void act('check-in', code.trim())
  }

  return <article className="sw-card">
    <div className="flex flex-wrap items-baseline justify-between gap-2">
      <h3 className="font-semibold text-heading">{booking.zone.name} · {booking.seat.label}</h3>
      <span role="status">{states[booking.state] ?? booking.state}</span>
    </div>
    <p>{displayTime(booking.slot.start)} 至 {displayTime(booking.slot.end)}</p>
    {booking.check_in_deadline && booking.actions.can_check_in && <p>签到截止：{displayTime(booking.check_in_deadline)}</p>}
    {booking.settle_reason && <details>
      <summary>查看释放来源</summary>
      <p>{settle[booking.settle_reason] ?? booking.settle_reason}（{booking.settle_reason}）</p>
      <p>政策版本：{booking.policy_version}</p>
      {booking.credit_delta != null && <p>本次信用变动：{booking.credit_delta} 分 · <Link className="sw-link" to="/student/credit">查看扣分与计分依据</Link></p>}
    </details>}
    {booking.actions.can_check_in && <form className="space-y-2" onSubmit={checkIn}>
      <label className="sw-field max-w-md">现场座位码<input required value={code} autoComplete="off" disabled={write.pending} onChange={(event) => {
        setCode(event.target.value); setInvalid(false); write.edited()
      }} /></label>
      <p className="text-sm">输入或粘贴现场座位码，由服务端校验。{demoEnabled() && <>演示码（仅供 mock）：<code>demo-{booking.seat.label}</code></>}</p>
      {invalid && <p role="alert" className="sw-error">请输入现场座位码。</p>}
      <button className="sw-primary" disabled={write.pending}>签到</button>
    </form>}
    <div className="flex flex-wrap gap-2">
      {booking.actions.can_release && <button type="button" className="sw-primary" disabled={write.pending} onClick={() => act('release')}>主动离座</button>}
      {booking.actions.can_away && <button type="button" className="sw-button" disabled={write.pending} onClick={() => act('away')}>暂离</button>}
      {booking.state === 'AWAY' && <button type="button" className="sw-button" disabled={write.pending} onClick={() => act('return')}>返回座位</button>}
      {booking.actions.can_cancel && <button type="button" className="sw-button" disabled={write.pending} onClick={() => act('cancel')}>取消预约</button>}
    </div>
    {write.pending && <p role="status">正在处理预约操作…</p>}
    <RequestError error={write.error} />
  </article>
}

export default function BookingsPage() {
  const [page, setPage] = useState(0)
  const [revision, setRevision] = useState(0)
  const load = useCallback((signal: AbortSignal) => apiGet('/bookings', { ...authOptions(signal), query: { page: String(page), size: '20' } }), [page])
  const result = useQuery(load, revision)
  return <section className="space-y-3">
    <h2 className="sw-title">我的预约</h2>
    {result.loading ? <p role="status">正在读取预约…</p> : 'error' in result ?
      <RequestError error={result.error} retry={() => setRevision((value) => value + 1)} /> : <>
        {result.data.items.length === 0 && <p>暂无预约。<Link className="sw-link" to="/student">去找座</Link></p>}
        {result.data.items.map((booking) => <BookingCard key={booking.id} initial={booking} />)}
        <Pagination {...result.data} change={setPage} />
      </>}
  </section>
}
