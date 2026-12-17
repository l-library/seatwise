import { Armchair, Ban, Check, CircleCheck, Clock3, Hourglass, MapPin, Search as SearchIcon, UserRound } from 'lucide-react'
import { useCallback, useEffect, useState, type FormEvent } from 'react'
import { Link } from 'react-router'
import { apiGet, apiPost, ApiError } from '../../api/client'
import type { components } from '../../api/schema'
import { authOptions } from '../../auth/session'
import RequestError from '../RequestError'
import { useQuery, useWrite } from '../requestState'
import { displayClock, displayDate, displayTime, shanghaiToday } from '../time'
import BookingDatePicker from './BookingDatePicker'
import PredictionPanel from './PredictionPanel'
import SeatLayoutPicker from './SeatLayoutPicker'

type Seat = components['schemas']['Seat']
type SeatAlternative = components['schemas']['SeatAlternative']
type Booking = components['schemas']['Booking']
type WaitlistEntry = components['schemas']['WaitlistEntry']
type Search = { zoneId: string; zoneName: string; start: string; duration: number }
const times = Array.from({ length: 48 }, (_, index) => `${String(Math.floor(index / 2)).padStart(2, '0')}:${index % 2 ? '30' : '00'}`)

const shanghaiLocal = (epoch: number) => new Date(epoch + 8 * 3_600_000).toISOString().slice(0, 16)
function defaultStart() {
  const next = shanghaiLocal(Math.ceil(Date.now() / 1_800_000) * 1_800_000)
  const time = next.slice(11)
  if (time > '21:00') return `${shanghaiLocal(Date.parse(`${next.slice(0, 10)}T10:00:00+08:00`) + 86_400_000).slice(0, 10)}T10:00`
  return time < '10:00' ? `${next.slice(0, 10)}T10:00` : next
}
const slotStart = (date: string, time: string) => `${date}T${time}:00+08:00`
const loadPolicy = (signal: AbortSignal) => apiGet('/policies/current', authOptions(signal))

export default function SeatBookingPage() {
  const [initial] = useState(defaultStart)
  const [clock, setClock] = useState(Date.now)
  useEffect(() => {
    const timer = window.setInterval(() => setClock(Date.now()), 30_000)
    return () => window.clearInterval(timer)
  }, [])
  const [date, setDate] = useState(initial.slice(0, 10))
  const [time, setTime] = useState(initial.slice(11))
  const [zoneId, setZoneId] = useState('')
  const [duration, setDuration] = useState('60')
  const [search, setSearch] = useState<Search>()
  const [seat, setSeat] = useState<Seat>()
  const [booking, setBooking] = useState<Booking>()
  const [validation, setValidation] = useState('')
  const [revision, setRevision] = useState(0)
  const [waitEntry, setWaitEntry] = useState<WaitlistEntry>()
  const write = useWrite()
  const waitWrite = useWrite()
  const policy = useQuery(loadPolicy, revision)
  const params = 'data' in policy && (!booking || booking.policy_version === policy.data.policy_version) ? policy.data.public_params : undefined
  const grace = params?.grace_period_minutes
  const noShowDelta = params?.credit_rule_deltas?.R_NO_SHOW
  const graceText = grace != null ? `预约开始后 ${grace} 分钟内` : '预约开始后的签到宽限期内'
  const noShowText = noShowDelta != null ? `记爽约（${noShowDelta} 分）` : '按当时生效的爽约规则计分'
  const loadZones = useCallback((signal: AbortSignal) => apiGet('/zones', { ...authOptions(signal), query: { date } }), [date])
  const zones = useQuery(loadZones, revision)
  const loadSeats = useCallback((signal: AbortSignal) => search ? apiGet('/zones/{zone_id}/seats', {
    ...authOptions(signal), pathParams: { zone_id: search.zoneId },
    query: { slot_start: search.start, duration_minutes: String(search.duration) },
  }) : Promise.resolve(undefined), [search])
  const map = useQuery(loadSeats, revision)
  const currentSeat = 'data' in map ? map.data?.seats.find((item) => item.id === seat?.id && item.status === 'AVAILABLE') : undefined
  const availableZones = !zones.loading && 'data' in zones ? zones.data.items : []
  const selectedZone = availableZones.find((zone) => zone.id === zoneId) ?? availableZones[0]
  const problem = write.error instanceof ApiError ? write.error.problem : undefined
  const expiredSlot = problem?.violations?.some((item) => item.code === 'SLOT_EXPIRED')
  const noAvailableSeats = Boolean(search && 'data' in map && map.data && map.data.seats.length > 0
    && map.data.seats.every((item) => item.status !== 'AVAILABLE'))

  function edited() {
    setSearch(undefined)
    setSeat(undefined)
    setBooking(undefined)
    setWaitEntry(undefined)
    setValidation('')
    write.edited()
    waitWrite.edited()
  }

  function findSeats(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!selectedZone) return
    const minutes = Number(duration)
    const start = slotStart(date, time)
    if (!/^\d{4}-\d{2}-\d{2}$/.test(date) || date < shanghaiToday() || !times.includes(time) ||
      !Number.isFinite(Date.parse(start)) || !Number.isSafeInteger(minutes) || minutes < 30 || minutes % 30 ||
      !Number.isFinite(new Date(Date.parse(start) + minutes * 60_000).valueOf())) {
      return setValidation('请选择有效日期、半点或整点时段与 30 分钟整数倍的时长。')
    }
    if (Date.parse(start) < Date.now()) return setValidation('预约开始时间已过，请选择之后的时段。')
    setValidation('')
    setSeat(undefined)
    setBooking(undefined)
    setWaitEntry(undefined)
    waitWrite.edited()
    setSearch((previous) => previous && previous.zoneId === selectedZone.id && previous.start === start && previous.duration === minutes
      ? previous : { zoneId: selectedZone.id, zoneName: selectedZone.name, start, duration: minutes })
    setRevision((value) => value + 1)
  }

  function selectAlternative(item: SeatAlternative, timestamp: number) {
    if (!search || Date.parse(search.start) < timestamp) return setValidation('此备选时段已不可用，请重新查看座位。')
    if (item.status && item.status !== 'AVAILABLE') return setValidation('此备选座位已不可用，请重新查看座位。')
    write.edited()
    setValidation('')
    setZoneId(item.zone.id)
    if (item.zone.id !== search.zoneId) {
      setSearch({ ...search, zoneId: item.zone.id, zoneName: item.zone.name })
    }
    setSeat({ id: item.id, label: item.label, status: 'AVAILABLE' })
    setRevision((value) => value + 1)
  }

  function acceptSuggestion(item: components['schemas']['Alternative']) {
    if (write.pending || booking) return
    if (Date.parse(item.slot.start) < Date.now() || !availableZones.some((zone) => zone.id === item.zone.id)) {
      return setValidation('建议已失效或该区域未开放，请重新查看座位。')
    }
    const local = shanghaiLocal(Date.parse(item.slot.start))
    edited()
    setDate(local.slice(0, 10))
    setTime(local.slice(11))
    setZoneId(item.zone.id)
    const minutes = (Date.parse(item.slot.end) - Date.parse(item.slot.start)) / 60_000
    setDuration(String(minutes))
    setSearch({ zoneId: item.zone.id, zoneName: item.zone.name, start: item.slot.start, duration: minutes })
    setRevision((value) => value + 1)
  }

  async function joinWaitlist() {
    if (!search || waitWrite.pending) return
    if (Date.parse(search.start) < Date.now()) return setValidation('候补时段已开始，请选择之后的时段。')
    setValidation('')
    setWaitEntry(undefined)
    const created = await waitWrite.run((idempotencyKey, signal) => apiPost('/waitlist', {
      zone_id: search.zoneId, slot_start: search.start, duration_minutes: search.duration,
    }, { ...authOptions(signal), idempotencyKey }))
    if (created) setWaitEntry(created)
  }

  async function confirm() {
    if (!currentSeat || !search || expiredSlot) return
    if (Date.parse(search.start) < Date.now()) return setValidation('预约开始时间已过，请选择之后的时段。')
    const created = await write.run((idempotencyKey, signal) => apiPost('/bookings', {
      seat_id: currentSeat.id, slot_start: search.start, duration_minutes: search.duration,
    }, { ...authOptions(signal), idempotencyKey }))
    if (created) setBooking(created)
  }

  const end = search ? new Date(Date.parse(search.start) + search.duration * 60_000).toISOString() : ''
  const deadline = booking?.check_in_deadline
  const deadlineText = deadline && booking
    ? `${displayDate(deadline) !== displayDate(booking.slot.start) ? '次日 ' : ''}${displayClock(deadline)}` : undefined

  return <>
    <section className="sw-card" aria-labelledby="find-seat">
      <h2 id="find-seat" className="sw-step"><span className="sw-step-number" aria-hidden="true">1</span>选择日期 / 时段 / 区域</h2>
      {zones.loading ? <p role="status">正在读取区域…</p> : 'error' in zones ?
        <RequestError error={zones.error} retry={() => setRevision((value) => value + 1)} /> :
        availableZones.length === 0 && <p>此日期没有开放区域。</p>}
      <form onSubmit={findSeats}>
        <fieldset className="grid grid-cols-2 items-end gap-3 lg:grid-cols-[repeat(4,minmax(0,1fr))_auto] lg:gap-4" disabled={write.pending}>
          <BookingDatePicker value={date} min={shanghaiLocal(clock).slice(0, 10)} onChange={(value) => { setDate(value); edited() }} />
          <label className="sw-field">开始时间<span className="sw-input-wrap"><Clock3 aria-hidden="true" size={20} />
            <select value={time} onChange={(event) => { setTime(event.target.value); edited() }}>{times.map((item) => <option key={item} disabled={Date.parse(slotStart(date, item)) < clock}>{item}</option>)}</select>
          </span></label>
          <label className="sw-field">区域<span className="sw-input-wrap"><MapPin aria-hidden="true" size={20} />
            <select value={selectedZone?.id ?? ''} required onChange={(event) => { setZoneId(event.target.value); edited() }}>
              {availableZones.map((zone) => <option key={zone.id} value={zone.id}>{zone.name}</option>)}
            </select>
          </span></label>
          <label className="sw-field">时长（分钟）<span className="sw-input-wrap"><Hourglass aria-hidden="true" size={20} />
            <input type="number" min="30" step="30" value={duration} required onChange={(event) => { setDuration(event.target.value); edited() }} />
          </span></label>
          <button type="submit" className="sw-primary col-span-2 lg:col-span-1 lg:px-6" disabled={!selectedZone}><SearchIcon aria-hidden="true" size={20} />查看座位</button>
        </fieldset>
      </form>
      {validation && <p className="sw-error" role="alert">{validation}</p>}
    </section>
    <section className="sw-card" aria-labelledby="select-seat">
      <div className="flex flex-wrap items-center gap-x-6 gap-y-1">
        <h2 id="select-seat" className="sw-step"><span className="sw-step-number" aria-hidden="true">2</span>选择座位</h2>
        {search && <p className="sw-muted text-xs">{search.zoneName} · {displayDate(search.start)} {displayClock(search.start)} · {search.duration} 分钟</p>}
      </div>
      <ul aria-label="座位状态图例" className="flex flex-wrap items-center gap-x-4 gap-y-2 text-xs">
        <li className="flex items-center gap-1.5"><Armchair aria-hidden="true" size={15} className="text-blue-500" />可约</li>
        <li className="flex items-center gap-1.5"><Check aria-hidden="true" size={15} className="text-blue-800" />已选</li>
        <li className="flex items-center gap-1.5"><UserRound aria-hidden="true" size={15} />已占</li>
        <li className="flex items-center gap-1.5"><Ban aria-hidden="true" size={15} />暂不开放</li>
      </ul>
      {!search ? <p className="sw-muted rounded-xl bg-canvas px-4 py-8 text-center text-sm">选择日期、时段和区域后，查看可预约的座位。</p> :
        map.loading ? <p role="status">正在读取座位…</p> : 'error' in map ?
          <RequestError error={map.error} retry={() => setRevision((value) => value + 1)} /> : map.data && <>
            <p className="sw-muted text-xs" role="status">共 {map.data.seats.length} 席 · 当前可约 {map.data.seats.filter((item) => item.status === 'AVAILABLE').length}
              {!map.data.seats.some((item) => item.status === 'AVAILABLE') && ' · 该时段没有可预约座位，请更换区域或时段。'}</p>
            <SeatLayoutPicker key={`${search.zoneId}-${revision}`} zoneId={search.zoneId} seats={map.data.seats} selected={currentSeat?.id}
              disabled={write.pending || Boolean(booking)} select={(item) => {
                if (seat?.id !== item.id) { setSeat(item); write.edited() }
              }} list={<ul aria-label="座位列表" className="grid grid-cols-4 gap-2 sm:gap-3">
              {map.data.seats.map((item) => {
                const selected = currentSeat?.id === item.id
                const label = item.status === 'AVAILABLE' ? '可约' : item.status === 'BOOKED' ? '已占' : '暂不开放'
                const Icon = selected ? Check : item.status === 'AVAILABLE' ? Armchair : item.status === 'BOOKED' ? UserRound : Ban
                return <li key={item.id}><button type="button" className="sw-seat" data-status={item.status} aria-label={`${item.label} · ${label}`} aria-pressed={selected}
                  disabled={item.status !== 'AVAILABLE' || write.pending || Boolean(booking)} onClick={() => {
                    if (seat?.id !== item.id) { setSeat(item); write.edited() }
                  }}><Icon aria-hidden="true" size={20} strokeWidth={1.8} /><span>{item.label}</span></button></li>
              })}
            </ul>} />
            {seat && !currentSeat && !booking && <p className="sw-error" role="alert">所选座位已不可用，请重新查看座位或选择其他座位。</p>}
          </>}
      {noAvailableSeats && !booking && <div className="mt-4 rounded-xl border p-4">
        {waitEntry ? <p role="status" className="text-sm">已加入候补，有座位释放时会按信用优先顺序通知你。<Link className="sw-link ml-1" to="/student/bookings">查看我的候补</Link></p> : <>
          <p className="text-sm text-heading">该时段没有可预约座位，可以加入候补；有座位释放时，将按信用优先顺序补位。</p>
          <button type="button" className="sw-button mt-3" disabled={waitWrite.pending} onClick={joinWaitlist}>{waitWrite.pending ? '正在加入候补…' : '加入候补'}</button>
          <RequestError error={waitWrite.error} />
        </>}
      </div>}
    </section>
    {currentSeat && search && !booking && <section className="sw-card sw-confirm" aria-labelledby="confirm-booking">
      <h2 className="sw-step" id="confirm-booking"><span className="sw-step-number" aria-hidden="true">3</span>确认预约信息</h2>
      <dl className="sw-summary">
        <dt>区域</dt><dd>{search.zoneName}</dd>
        <dt>座位</dt><dd>{currentSeat.label}</dd>
        <dt>日期</dt><dd>{displayDate(search.start)}</dd>
        <dt>时段</dt><dd>{displayClock(search.start)} – {displayDate(search.start) !== displayDate(end) && `${displayDate(end)} `}{displayClock(end)}</dd>
        <dt>时长</dt><dd>{search.duration} 分钟</dd>
      </dl>
      {policy.loading ? <p role="status">正在读取签到与计分规则…</p> : 'error' in policy && <RequestError error={policy.error} retry={() => setRevision((value) => value + 1)} />}
      <p>请在{graceText}到达座位完成签到；逾期{noShowText}并自动释放座位。</p>
      <div className="flex flex-col gap-3 sm:flex-row-reverse">
        <button type="button" className="sw-primary" disabled={write.pending || expiredSlot} onClick={confirm}><Check aria-hidden="true" size={20} />{write.pending ? '正在提交…' : '确认预约'}</button>
        <button type="button" className="sw-button" disabled={write.pending} onClick={() => { setSeat(undefined); write.edited() }}>取消选择</button>
      </div>
      <RequestError error={write.error} />
      {expiredSlot && <p role="status">该时段已开始，请选择之后的时段并重新查看座位。</p>}
      {problem?.alternatives?.length ? <ul aria-label="同一时段的备选座位" className="space-y-3">{problem.alternatives.map((item) =>
        <li key={item.id}>
          <button type="button" className="sw-button" disabled={write.pending} onClick={() => selectAlternative(item, Date.now())}>
            选择备选座位：{item.zone.name} · {item.label}
          </button>
        </li>)}</ul> : problem?.code === 'SEAT_TAKEN' && <p>暂无可用备选，请重新选择区域或时段。</p>}
      {problem?.suggested_slots?.length ? <ul aria-label="备选时段">{problem.suggested_slots.map((item, index) =>
        <li key={index}>{displayTime(item.start)} 至 {displayTime(item.end)}</li>)}</ul> : null}
    </section>}
    {search && !booking && <PredictionPanel key={`${search.zoneId}-${search.start}-${search.duration}-${revision}`} search={search} zones={availableZones} disabled={write.pending} accept={acceptSuggestion} />}
    {booking && <section className="sw-card sw-confirm" role="status">
      <h2 className="sw-title flex items-center gap-2"><CircleCheck aria-hidden="true" className="text-blue-500" />预约已提交</h2>
      <p>{booking.zone.name} · {booking.seat.label} · {displayDate(booking.slot.start)} {displayClock(booking.slot.start)} – {displayDate(booking.slot.start) !== displayDate(booking.slot.end) && `${displayDate(booking.slot.end)} `}{displayClock(booking.slot.end)}</p>
      <p>{deadlineText
        ? `请于 ${deadlineText} 前到达座位完成签到（窗口 ${displayClock(booking.slot.start)}–${deadlineText}）。`
        : `请在${graceText}到达座位完成签到。`}在“我的预约”输入现场座位码即可签到。逾期未签到将自动释放座位并{noShowText}。</p>
      <Link className="sw-link" to="/student/bookings">查看我的预约</Link>
    </section>}
  </>
}
