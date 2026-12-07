import { useCallback, useEffect, useState, type FormEvent } from 'react'
import { Link } from 'react-router'
import { apiGet, apiPost, ApiError } from '../../api/client'
import type { components } from '../../api/schema'
import { authOptions } from '../../auth/session'
import RequestError from '../RequestError'
import { useQuery, useWrite } from '../requestState'
import { displayTime, shanghaiToday } from '../time'

type Seat = components['schemas']['Seat']
type Booking = components['schemas']['Booking']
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
  const write = useWrite()
  const loadZones = useCallback((signal: AbortSignal) => apiGet('/zones', { ...authOptions(signal), query: { date } }), [date])
  const zones = useQuery(loadZones, revision)
  const loadSeats = useCallback((signal: AbortSignal) => search ? apiGet('/zones/{zone_id}/seats', {
    ...authOptions(signal), pathParams: { zone_id: search.zoneId },
    query: { slot_start: search.start, duration_minutes: String(search.duration) },
  }) : Promise.resolve(undefined), [search])
  const map = useQuery(loadSeats, revision)
  const availableZones = !zones.loading && 'data' in zones ? zones.data.items : []
  const selectedZone = availableZones.find((zone) => zone.id === zoneId) ?? availableZones[0]
  const problem = write.error instanceof ApiError ? write.error.problem : undefined

  function edited() {
    setSearch(undefined)
    setSeat(undefined)
    setBooking(undefined)
    setValidation('')
    write.edited()
  }

  function findSeats(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!selectedZone) return
    const minutes = Number(duration)
    const start = slotStart(date, time)
    if (!/^\d{4}-\d{2}-\d{2}$/.test(date) || date < shanghaiToday() || !times.includes(time) ||
      !Number.isFinite(Date.parse(start)) || !Number.isSafeInteger(minutes) || minutes < 30 || minutes % 30) {
      return setValidation('请选择有效日期、半点或整点时段与 30 分钟整数倍的时长。')
    }
    if (Date.parse(start) < Date.now()) return setValidation('预约开始时间已过，请选择之后的时段。')
    setValidation('')
    setSeat(undefined)
    setBooking(undefined)
    setSearch((previous) => previous && previous.zoneId === selectedZone.id && previous.start === start && previous.duration === minutes
      ? previous : { zoneId: selectedZone.id, zoneName: selectedZone.name, start, duration: minutes })
    setRevision((value) => value + 1)
  }

  function selectAlternative({ zone, slot }: components['schemas']['Alternative'], selectedAt: number) {
    const epoch = Date.parse(slot.start)
    const minutes = (Date.parse(slot.end) - epoch) / 60_000
    if (!Number.isFinite(epoch) || epoch < selectedAt || epoch % 1_800_000 || !Number.isSafeInteger(minutes) || minutes < 30 || minutes % 30) {
      return setValidation('此备选时段已不可用，请重新查看座位。')
    }
    const local = shanghaiLocal(epoch)
    const nextDate = local.slice(0, 10)
    const nextTime = local.slice(11)
    edited()
    setDate(nextDate); setTime(nextTime); setZoneId(zone.id); setDuration(String(minutes))
    setSearch({ zoneId: zone.id, zoneName: zone.name, start: slotStart(nextDate, nextTime), duration: minutes })
    setRevision((value) => value + 1)
  }

  async function confirm() {
    if (!seat || !search) return
    if (Date.parse(search.start) < Date.now()) return setValidation('预约开始时间已过，请选择之后的时段。')
    const created = await write.run((idempotencyKey, signal) => apiPost('/bookings', {
      seat_id: seat.id, slot_start: search.start, duration_minutes: search.duration,
    }, { ...authOptions(signal), idempotencyKey }))
    if (created) setBooking(created)
  }

  return <>
    <section className="sw-card" aria-labelledby="find-seat">
      <h2 id="find-seat" className="sw-title">1. 选时段看座</h2>
      <p>所有时段均为北京时间（UTC+8）。</p>
      {zones.loading ? <p role="status">正在读取区域…</p> : 'error' in zones ?
        <RequestError error={zones.error} retry={() => setRevision((value) => value + 1)} /> :
        availableZones.length === 0 && <p>此日期没有开放区域。</p>}
      <form onSubmit={findSeats}>
        <fieldset className="grid gap-3 sm:grid-cols-2" disabled={write.pending}>
          <label className="sw-field">日期<input type="date" value={date} min={shanghaiLocal(clock).slice(0, 10)} required onChange={(event) => { setDate(event.target.value); edited() }} /></label>
          <label className="sw-field">开始时间<select value={time} onChange={(event) => { setTime(event.target.value); edited() }}>{times.map((item) => <option key={item} disabled={Date.parse(slotStart(date, item)) < clock}>{item}</option>)}</select></label>
          <label className="sw-field">区域<select value={selectedZone?.id ?? ''} required onChange={(event) => { setZoneId(event.target.value); edited() }}>
            {availableZones.map((zone) => <option key={zone.id} value={zone.id}>{zone.name}</option>)}
          </select></label>
          <label className="sw-field">时长（分钟）<input type="number" min="30" step="30" value={duration} required onChange={(event) => { setDuration(event.target.value); edited() }} /></label>
          <button type="submit" className="sw-primary w-fit" disabled={!selectedZone}>查看座位</button>
        </fieldset>
      </form>
      {validation && <p className="sw-error" role="alert">{validation}</p>}
      {search && (map.loading ? <p role="status">正在读取座位…</p> : 'error' in map ?
        <RequestError error={map.error} retry={() => setRevision((value) => value + 1)} /> : map.data && <div className="space-y-2">
          <p>{map.data.seats.some((item) => item.status === 'AVAILABLE') ? '请选择可预约座位。' : '该时段没有可预约座位，请更换区域或时段。'}</p>
          <ul aria-label="座位列表" className="grid grid-cols-2 gap-2 sm:grid-cols-4">
            {map.data.seats.map((item) => <li key={item.id}><button type="button" className="sw-button w-full" aria-pressed={seat?.id === item.id}
              disabled={item.status !== 'AVAILABLE' || write.pending || Boolean(booking)} onClick={() => {
                if (seat?.id !== item.id) { setSeat(item); write.edited() }
              }}>{item.label} · {item.status === 'AVAILABLE' ? '可约' : item.status === 'BOOKED' ? '已占' : '不可用'}</button></li>)}
          </ul>
        </div>)}
    </section>
    {seat && search && !booking && <section className="sw-card" aria-labelledby="confirm-booking">
      <h2 className="sw-title" id="confirm-booking">2. 确认预约信息</h2>
      <p>{search.zoneName} · {seat.label} · {displayTime(search.start)} 起 {search.duration} 分钟</p>
      <button type="button" className="sw-primary" disabled={write.pending} onClick={confirm}>{write.pending ? '正在提交…' : '3. 提交预约'}</button>
      <RequestError error={write.error} />
      {problem?.alternatives?.length ? <ul aria-label="备选区域与时段">{problem.alternatives.map((item, index) =>
        <li key={index} className="space-y-1">
          <p>{item.reason}</p>
          <button type="button" className="sw-button" disabled={write.pending} onClick={() => selectAlternative(item, Date.now())}>查看备选：{item.zone.name} · {displayTime(item.slot.start)}</button>
        </li>)}</ul> : problem?.code === 'SEAT_TAKEN' && <p>暂无可用备选，请重新选择区域或时段。</p>}
      {problem?.suggested_slots?.length ? <ul aria-label="备选时段">{problem.suggested_slots.map((item, index) =>
        <li key={index}>{displayTime(item.start)} 至 {displayTime(item.end)}</li>)}</ul> : null}
    </section>}
    {booking && <section className="sw-card" role="status">
      <h2 className="sw-title">预约已提交</h2>
      <p>{booking.zone.name} · {booking.seat.label} · {displayTime(booking.slot.start)}</p>
      <Link className="sw-link" to="/student/bookings">查看我的预约</Link>
    </section>}
  </>
}
