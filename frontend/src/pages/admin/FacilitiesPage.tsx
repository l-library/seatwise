import { useCallback, useState, type FormEvent } from 'react'
import { Link } from 'react-router'
import { apiGet, apiImportSeats, apiPatch, apiPost } from '../../api/client'
import type { components } from '../../api/schema'
import { authOptions } from '../../auth/session'
import RequestError from '../RequestError'
import { useQuery, useWrite } from '../requestState'
import { displayTime } from '../time'

type Zone = components['schemas']['Zone']
const zoneStatuses = { ACTIVE: '正常开放', CLOSED: '已关闭' }
type ManagedSeat = components['schemas']['ManagedSeat']
const loadZones = (signal: AbortSignal) => apiGet('/zones', authOptions(signal))
const validClock = (value: string) => /^(?:[01]\d|2[0-3]):[0-5]\d$/.test(value)

function ZoneForm({ zone, saved }: { zone?: Zone; saved: (name: string) => void }) {
  const [validation, setValidation] = useState('')
  const write = useWrite()
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const data = new FormData(event.currentTarget)
    const name = String(data.get('name')).trim()
    const reason = String(data.get('reason')).trim()
    const open_from = String(data.get('from'))
    const open_to = String(data.get('to'))
    const capacityInput = String(data.get('capacity') ?? '')
    const capacity = Number(capacityInput)
    const statusValue = String(data.get('status') ?? '').trim()
    const status = statusValue === 'ACTIVE' || statusValue === 'CLOSED' ? statusValue : ''
    if (!name || !reason || !validClock(open_from) || !validClock(open_to) || open_from >= open_to) {
      return setValidation('请填写名称和理由，并设置同日有效的开放起止时间。')
    }
    if ((!zone || capacityInput) && (!Number.isSafeInteger(capacity) || capacity < 1)) {
      return setValidation('容量须为正整数。')
    }
    const fields = { name, open_from, open_to, reason }
    const updated = await write.run((idempotencyKey, signal) => {
      const opts = { ...authOptions(signal), idempotencyKey }
      return zone ? apiPatch('/admin/zones/{zone_id}', {
        ...fields, ...(capacityInput ? { capacity } : {}), ...(status ? { status } : {}),
      }, { ...opts, pathParams: { zone_id: zone.id } })
        : apiPost('/admin/zones', { ...fields, capacity }, opts)
    })
    if (updated) saved(updated.name)
  }
  return <form className="sw-card" onSubmit={submit} onChange={() => { write.edited(); setValidation('') }}>
    <h3 className="font-semibold text-heading">{zone ? `编辑区域：${zone.name}` : '新增区域'}</h3>
    <fieldset className="grid gap-2 sm:grid-cols-2" disabled={write.pending}>
      <label className="sw-field">区域名称<input name="name" defaultValue={zone?.name} required /></label>
      <div>
        <label className="sw-field">容量（座）<input type="number" name="capacity" min="1" step="1" required={!zone}
          defaultValue={zone?.capacity} aria-describedby={zone ? 'zone-capacity-hint' : undefined} /></label>
        {zone && <p id="zone-capacity-hint" className="sw-muted text-xs">当前容量{zone.capacity === undefined ? '保持不变' : `为 ${zone.capacity}`}，留空不修改。</p>}
      </div>
      <label className="sw-field">开放起点<input name="from" type="time" defaultValue={zone?.open_from} required /></label>
      <label className="sw-field">开放终点<input name="to" type="time" defaultValue={zone?.open_to} required /></label>
      {zone && <div>
        <label className="sw-field">区域状态<select name="status" defaultValue={zone.status ?? ''} aria-describedby="zone-status-hint">
          <option value="">保持不变</option>
          <option value="ACTIVE">正常开放</option>
          <option value="CLOSED">已关闭</option>
        </select></label>
        <p id="zone-status-hint" className="sw-muted text-xs">当前状态{zone.status === undefined ? '保持不变' : `为 ${zoneStatuses[zone.status]}`}，留空不修改。关闭后暂停接收新预约。</p>
      </div>}
      <label className="sw-field">维护理由<input name="reason" required /></label>
      <button className="sw-primary w-fit self-end">{write.pending ? '保存中…' : '保存区域'}</button>
    </fieldset>
    {validation && <p role="alert" className="sw-error">{validation}</p>}
    <RequestError error={write.error} />
  </form>
}

function SeatMaintenance({ zone, imported }: { zone: Zone; imported: () => void }) {
  const [revision, setRevision] = useState(0)
  const [selected, setSelected] = useState<ManagedSeat>()
  const [validation, setValidation] = useState('')
  const [notice, setNotice] = useState('')
  const write = useWrite()
  const load = useCallback((signal: AbortSignal) => apiGet('/admin/zones/{zone_id}/seats', {
    ...authOptions(signal), pathParams: { zone_id: zone.id },
  }), [zone.id])
  const seats = useQuery(load, revision)

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!selected) return
    const reason = String(new FormData(event.currentTarget).get('reason')).trim()
    if (!reason) return setValidation('请输入维护理由。')
    const status = selected.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE'
    const done = await write.run((idempotencyKey, signal) => apiPatch('/admin/seats/{seat_id}', { status, reason }, {
      ...authOptions(signal), pathParams: { seat_id: selected.id }, idempotencyKey,
    }))
    if (done) {
      setNotice(`${selected.label} 已${status === 'ACTIVE' ? '启用' : '停用'}。`)
      setSelected(undefined)
      setRevision((value) => value + 1)
    }
  }

  return <div className="sw-card">
    <h3 className="text-base font-semibold text-heading">座位维护：{zone.name}</h3>
    {notice && <p role="status">{notice}</p>}
    {seats.loading ? <p role="status">正在读取维护座位…</p> : 'error' in seats ?
      <RequestError error={seats.error} retry={() => setRevision((value) => value + 1)} /> : <>
        {!seats.data.items.length && <p>此区域暂无座位。</p>}
        <ul className="grid gap-2 sm:grid-cols-2">{seats.data.items.map((seat) => <li key={seat.id} className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-line bg-code px-3 py-2">
          <span className="flex items-center gap-2"><span className="font-medium text-heading">{seat.label}</span><span className="rounded-full bg-canvas px-2.5 py-0.5 text-xs font-medium text-content">{seat.status === 'ACTIVE' ? '启用' : '停用'}</span></span>
          <button type="button" className="sw-button" disabled={write.pending} aria-pressed={selected?.id === seat.id} onClick={() => {
            if (seat.id !== selected?.id) { setSelected(seat); setValidation(''); write.edited() }
          }}>{seat.status === 'ACTIVE' ? '停用' : '启用'} {seat.label}</button>
        </li>)}</ul>
      </>}
    {selected && <form key={selected.id} className="space-y-2" onSubmit={submit} onChange={() => { write.edited(); setValidation('') }}>
      <fieldset className="space-y-2" disabled={write.pending}>
        <label className="sw-field">{selected.label} 启停理由<input name="reason" required /></label>
        <button className="sw-primary">{write.pending ? '保存中…' : '保存座位状态'}</button>
      </fieldset>
      {validation && <p role="alert" className="sw-error">{validation}</p>}
      <RequestError error={write.error} />
    </form>}
    <SeatImport zone={zone} imported={() => { setRevision((value) => value + 1); imported() }} />
  </div>
}

export default function FacilitiesPage() {
  const [revision, setRevision] = useState(0)
  const [editing, setEditing] = useState<string>()
  const [managed, setManaged] = useState<Zone>()
  const [closing, setClosing] = useState<Zone>()
  const [creating, setCreating] = useState(false)
  const [notice, setNotice] = useState('')
  const result = useQuery(loadZones, revision)
  const zones = !result.loading && 'data' in result ? result.data.items : []
  const editZone = zones.find((zone) => zone.id === editing)
  function saved(name: string) {
    setNotice(`${name} 已保存。`); setEditing(undefined); setCreating(false); setRevision((value) => value + 1)
  }
  return <section className="space-y-3">
    <h2 className="sw-title">区域与座位维护</h2>
    {notice && <p role="status">{notice}</p>}
    <button className="sw-primary" type="button" disabled={Boolean(editing) || creating} onClick={() => { setManaged(undefined); setClosing(undefined); setCreating(true) }}>新增区域</button>
    {result.loading ? <p role="status">正在读取区域…</p> : 'error' in result ?
      <RequestError error={result.error} retry={() => setRevision((value) => value + 1)} /> : <>
        {!zones.length && <p>暂无区域。</p>}
        <ul className="grid gap-3 lg:grid-cols-2">{zones.map((zone) => <li key={zone.id} className="sw-card">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <h3 className="font-semibold text-heading">{zone.name}</h3>
            <span className="rounded-full bg-canvas px-2.5 py-0.5 text-xs font-medium text-content">{zoneStatuses[zone.status ?? 'ACTIVE']}</span>
          </div>
          <dl className="grid grid-cols-3 gap-x-4 gap-y-2 text-sm">
            <div><dt className="sw-muted text-xs">开放时段</dt><dd className="mt-0.5 font-medium text-heading">{zone.open_from}–{zone.open_to}</dd></div>
            <div><dt className="sw-muted text-xs">座位数</dt><dd className="mt-0.5 font-medium text-heading">{zone.seat_total}</dd></div>
            <div><dt className="sw-muted text-xs">容量</dt><dd className="mt-0.5 font-medium text-heading">{zone.capacity ?? '按启用座位数'}</dd></div>
          </dl>
          <div className="flex flex-wrap gap-2 border-t border-line pt-4">
            <Link className="sw-button" to={`/admin/facilities/${encodeURIComponent(zone.id)}/layout`}>座位布局：{zone.name}</Link>
            <button type="button" className="sw-button" disabled={Boolean(editing) || creating} onClick={() => { setManaged(undefined); setClosing(undefined); setEditing(zone.id) }}>编辑 {zone.name}</button>
            <button type="button" className="sw-button" disabled={Boolean(editing) || creating} aria-pressed={managed?.id === zone.id} onClick={() => { setClosing(undefined); setManaged(zone) }}>维护 {zone.name} 座位</button>
            <button type="button" className="sw-button" disabled={Boolean(editing) || creating} aria-pressed={closing?.id === zone.id} onClick={() => { setManaged(undefined); setClosing(zone) }}>临时关闭 {zone.name}</button>
          </div>
        </li>)}</ul>
      </>}
    {creating && <ZoneForm saved={saved} />}
    {editZone && <ZoneForm key={editZone.id} zone={editZone} saved={saved} />}
    {(creating || editing) && <button className="sw-button" type="button" onClick={() => { setEditing(undefined); setCreating(false) }}>关闭区域表单</button>}
    {managed && <SeatMaintenance key={managed.id} zone={managed} imported={() => setRevision((value) => value + 1)} />}
    {closing && <ClosureForm key={closing.id} zone={closing} />}
  </section>
}

function SeatImport({ zone, imported }: { zone: Zone; imported: () => void }) {
  const write = useWrite()
  const [file, setFile] = useState<File>()
  const [result, setResult] = useState<components['schemas']['SeatImportResult']>()
  const [validation, setValidation] = useState('')
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!file?.size) return setValidation('请选择非空 CSV 文件。')
    const reason = String(new FormData(event.currentTarget).get('reason')).trim()
    if (!reason) return setValidation('请填写导入理由。')
    const complete = await write.run((idempotencyKey, signal) => apiImportSeats(zone.id, file, reason, { ...authOptions(signal), idempotencyKey }))
    if (complete) { setResult(complete); imported() }
  }
  return <form className="space-y-2 border-t border-line pt-3" onSubmit={submit} onChange={() => { write.edited(); setResult(undefined); setValidation('') }}>
    <h4 className="font-semibold text-heading">批量导入座位</h4>
    <fieldset className="space-y-2" disabled={write.pending}>
      <label className="sw-field">座位 CSV 文件<input name="file" type="file" accept=".csv,text/csv" required onChange={(event) => setFile(event.currentTarget.files?.[0])} /></label>
      <label className="sw-field">导入理由<input name="reason" required /></label>
      <button className="sw-button">{write.pending ? '正在导入…' : '导入 CSV'}</button>
    </fieldset>
    {validation && <p className="sw-error" role="alert">{validation}</p>}
    <RequestError error={write.error} />
    {result && <div role="status">
      <p>已导入 {result.imported} 条，跳过 {result.skipped} 条。</p>
      {result.errors.length > 0 && <ul className="list-disc pl-5">{result.errors.map(({ line, message }, index) => <li key={index}>第 {line} 行：{message}</li>)}</ul>}
    </div>}
  </form>
}

function ClosureForm({ zone }: { zone: Zone }) {
  const write = useWrite()
  const [result, setResult] = useState<components['schemas']['Closure']>()
  const [validation, setValidation] = useState('')
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const data = new FormData(event.currentTarget)
    const start = String(data.get('from'))
    const end = String(data.get('to'))
    const reason = String(data.get('reason')).trim()
    const from = `${start}:00+08:00`
    const to = `${end}:00+08:00`
    const localMinutes = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/
    if (!reason || !localMinutes.test(start) || !localMinutes.test(end) ||
      !Number.isFinite(Date.parse(from)) || !Number.isFinite(Date.parse(to)) || Date.parse(from) >= Date.parse(to)) {
      return setValidation('请填写闭馆理由，并确认结束时间晚于开始时间。')
    }
    const complete = await write.run((idempotencyKey, signal) => apiPost('/admin/zones/{zone_id}/closures', { from, to, reason }, {
      ...authOptions(signal), idempotencyKey, pathParams: { zone_id: zone.id },
    }))
    if (complete) setResult(complete)
  }
  return <form className="sw-card" onSubmit={submit} onChange={() => { write.edited(); setResult(undefined); setValidation('') }}>
    <h3 className="font-semibold text-heading">临时闭馆：{zone.name}</h3>
    <fieldset className="grid gap-2 sm:grid-cols-2" disabled={write.pending}>
      <label className="sw-field">闭馆开始<input name="from" type="datetime-local" required /></label>
      <label className="sw-field">闭馆结束<input name="to" type="datetime-local" required /></label>
      <label className="sw-field">闭馆理由<input name="reason" required /></label>
      <button className="sw-primary w-fit self-end">{write.pending ? '保存中…' : '保存临时闭馆'}</button>
    </fieldset>
    {validation && <p className="sw-error" role="alert">{validation}</p>}
    <RequestError error={write.error} />
    {result && <p role="status">闭馆已保存：{displayTime(result.from)} 至 {displayTime(result.to)}，理由：{result.reason}</p>}
  </form>
}
