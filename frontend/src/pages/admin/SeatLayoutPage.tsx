import { useCallback, useEffect, useRef, useState } from 'react'
import { Link, useBlocker, useParams } from 'react-router'
import { apiGet, apiGetSeatLayoutImage, apiSaveSeatLayout } from '../../api/client'
import type { components } from '../../api/schema'
import { authOptions } from '../../auth/session'
import SeatPlan, { type PlanSeat } from '../../components/SeatPlan'
import { useObjectUrl } from '../../components/useObjectUrl'
import { nextSeatLabel } from './seatNumbering'
import RequestError from '../RequestError'
import { useQuery, useWrite } from '../requestState'

type Layout = components['schemas']['SeatLayout']
type Zone = components['schemas']['Zone']
type DraftSeat = PlanSeat & { existing: boolean }
type Draft = { seats: DraftSeat[]; image?: Layout['image']; imageFile?: File }
const fromLayout = (layout: Layout): Draft => ({ seats: layout.seats.map((seat) => ({ ...seat, existing: true })), image: layout.image })

async function inspectImage(file: File): Promise<Layout['image']> {
  if (!['image/png', 'image/jpeg', 'image/webp'].includes(file.type) || !file.size || file.size > 10 * 1024 * 1024) {
    throw new Error('请选择 PNG、JPEG 或 WebP 图片，不能为空且不得超过 10 MiB。')
  }
  const url = URL.createObjectURL(file)
  try {
    const image = new Image()
    image.src = url
    await image.decode()
    if (!image.naturalWidth || !image.naturalHeight || image.naturalWidth * image.naturalHeight > 20_000_000) {
      throw new Error('图片不得超过 2000 万像素。')
    }
    return { width: image.naturalWidth, height: image.naturalHeight, media_type: file.type as NonNullable<Layout['image']>['media_type'] }
  } catch (error) {
    throw error instanceof Error ? error : new Error('图片无法读取。')
  } finally {
    URL.revokeObjectURL(url)
  }
}

export default function SeatLayoutPage() {
  const { zoneId = '' } = useParams()
  const [revision, setRevision] = useState(0)
  const load = useCallback(async (signal: AbortSignal) => {
    const [layout, zones] = await Promise.all([
      apiGet('/zones/{zone_id}/layout', { ...authOptions(signal), pathParams: { zone_id: zoneId } }),
      apiGet('/zones', authOptions(signal)),
    ])
    return { layout, zone: zones.items.find((zone) => zone.id === zoneId) }
  }, [zoneId])
  const result = useQuery(load, revision)
  return result.loading ? <p role="status">正在读取区域布局…</p> : 'error' in result
    ? <RequestError error={result.error} retry={() => setRevision((value) => value + 1)} />
    : <LayoutEditor key={`${zoneId}:${revision}`} zoneId={zoneId} initial={result.data.layout} zone={result.data.zone}
      reload={() => setRevision((value) => value + 1)} />
}

function LayoutEditor({ zoneId, initial, zone, reload }: { zoneId: string; initial: Layout; zone?: Zone; reload: () => void }) {
  const [committed, setCommitted] = useState(initial)
  const [base, setBase] = useState(() => fromLayout(initial))
  const [history, setHistory] = useState<{ past: Draft[]; present: Draft; future: Draft[] }>({ past: [], present: base, future: [] })
  const draft = history.present
  const dirty = draft !== base
  const [editing, setEditing] = useState(false)
  const [mode, setMode] = useState<'select' | 'add' | 'place'>('select')
  const [selected, setSelected] = useState('')
  const [auto, setAuto] = useState(true)
  const [prefix, setPrefix] = useState('')
  const [start, setStart] = useState('1')
  const [digits, setDigits] = useState('3')
  const [manual, setManual] = useState('')
  const [reason, setReason] = useState('')
  const [validation, setValidation] = useState('')
  const [notice, setNotice] = useState('')
  const [decoding, setDecoding] = useState(false)
  const [brokenSrc, setBrokenSrc] = useState('')
  const write = useWrite()
  const blocker = useBlocker(dirty)
  const loadImage = useCallback((signal: AbortSignal) => committed.image
    ? apiGetSeatLayoutImage(zoneId, committed.version, authOptions(signal)) : Promise.resolve(undefined), [zoneId, committed])
  const [imageRevision, setImageRevision] = useState(0)
  const image = useQuery(loadImage, imageRevision)
  const storedSrc = useObjectUrl('data' in image ? image.data : undefined)
  const previewSrc = useObjectUrl(draft.imageFile)
  const src = draft.imageFile ? previewSrc : storedSrc
  const seat = draft.seats.find((item) => item.id === selected)
  const locked = write.pending || decoding
  const unplaced = draft.seats.filter((item) => item.x == null)

  useEffect(() => {
    if (!dirty) return
    const warn = (event: BeforeUnloadEvent) => { event.preventDefault(); event.returnValue = '' }
    window.addEventListener('beforeunload', warn)
    return () => window.removeEventListener('beforeunload', warn)
  }, [dirty])

  function commit(next: Draft) {
    setHistory((value) => ({ past: [...value.past, value.present], present: next, future: [] }))
    write.edited(); setValidation(''); setNotice('')
  }
  function changeSeat(id: string, fields: Partial<DraftSeat>) {
    commit({ ...draft, seats: draft.seats.map((item) => item.id === id ? { ...item, ...fields } : item) })
  }
  function undo() {
    setHistory((value) => value.past.length ? { past: value.past.slice(0, -1), present: value.past.at(-1)!, future: [value.present, ...value.future] } : value)
    write.edited(); setValidation('')
  }
  function redo() {
    setHistory((value) => value.future.length ? { past: [...value.past, value.present], present: value.future[0], future: value.future.slice(1) } : value)
    write.edited(); setValidation('')
  }
  function place(point: { x: number; y: number }) {
    if (mode === 'place') {
      if (!seat || seat.x != null) return setValidation('请先选择一个未定位座位。')
      changeSeat(seat.id, point)
    } else if (mode === 'add') {
      try {
        const numbered = auto ? nextSeatLabel(draft.seats, prefix, Number(start), Number(digits)) : undefined
        const label = numbered?.label ?? manual.trim()
        if (!label || label.length > 32 || draft.seats.some((item) => item.label.toLowerCase() === label.toLowerCase())) {
          return setValidation('新座位名称须为 1–32 字符且本区域内唯一。')
        }
        const id = `new:${crypto.randomUUID()}`
        commit({ ...draft, seats: [...draft.seats, { id, label, status: 'ACTIVE', existing: false, ...point }] })
        setSelected(id)
        if (numbered) setStart(String(numbered.next))
        else setManual('')
      } catch (error) { setValidation(error instanceof Error ? error.message : '编号无效。') }
    }
  }
  async function replaceImage(file?: File) {
    if (!file) return
    setDecoding(true); setValidation('')
    try {
      const info = await inspectImage(file)
      commit({ ...draft, image: info, imageFile: file })
      setNotice('底图仅为预览；原标点保留相对位置，请逐一核对后保存。')
    } catch (error) { setValidation(error instanceof Error ? error.message : '图片无法读取。') }
    finally { setDecoding(false) }
  }
  async function save() {
    const labels = new Set<string>()
    if (!reason.trim() || reason.trim().length > 500) return setValidation('请输入 1–500 字符的维护理由。')
    for (const item of draft.seats) {
      const label = item.label.trim()
      if (!label || label.length > 32 || labels.has(label.toLowerCase())) return setValidation('座位名称须为 1–32 字符且本区域内唯一。')
      labels.add(label.toLowerCase())
      if ((item.x == null) !== (item.y == null) || item.x != null && (!Number.isFinite(item.x) || !Number.isFinite(item.y) || item.x < 0 || item.x > 1 || item.y! < 0 || item.y! > 1)) {
        return setValidation('座位坐标须为 0–100% 范围内的有效数字。')
      }
    }
    setValidation('')
    const done = await write.run((idempotencyKey, signal) => apiSaveSeatLayout(zoneId, {
      version: committed.version, reason: reason.trim(), seats: draft.seats.map((item) => ({
        ...(item.existing ? { id: item.id } : {}), label: item.label.trim(),
        ...(item.x == null ? {} : { x: item.x, y: item.y }),
      })),
    }, draft.imageFile, { ...authOptions(signal), idempotencyKey }))
    if (done) {
      const next = fromLayout(done)
      setCommitted(done); setBase(next); setHistory({ past: [], present: next, future: [] })
      setEditing(false); setReason(''); setSelected(''); setNotice('布局已整批保存，学生端重新查询即可使用。')
    }
  }

  return <section className="space-y-4">
    <Link className="sw-link" to="/admin/facilities">返回区域与座位</Link>
    <div className="sw-card">
      <h2 className="sw-title">座位布局：{zone?.name ?? zoneId}</h2>
      <dl className="grid grid-cols-2 gap-2 sm:grid-cols-3 lg:grid-cols-5">
        <div className="rounded-xl border border-line bg-code px-3 py-2"><dt className="sw-muted text-xs">座位数</dt><dd className="mt-0.5 font-semibold text-heading">{draft.seats.length} 席</dd></div>
        <div className="rounded-xl border border-line bg-code px-3 py-2"><dt className="sw-muted text-xs">已启用</dt><dd className="mt-0.5 font-semibold text-heading">{draft.seats.filter((item) => item.status === 'ACTIVE').length} 席</dd></div>
        <div className="rounded-xl border border-line bg-code px-3 py-2"><dt className="sw-muted text-xs">未定位</dt><dd className="mt-0.5 font-semibold text-heading">{unplaced.length} 席</dd></div>
        <div className="rounded-xl border border-line bg-code px-3 py-2"><dt className="sw-muted text-xs">预约配额</dt><dd className="mt-0.5 font-semibold text-heading">{zone?.capacity ?? '按启用座位数'}</dd></div>
        <div className="rounded-xl border border-line bg-code px-3 py-2"><dt className="sw-muted text-xs">版本</dt><dd className="mt-0.5 font-semibold text-heading">{committed.version}</dd></div>
      </dl>
      <p className="sw-muted text-sm">新增座位保存后默认启用；不会自动提高已设置配额。停用座位请返回原维护入口。</p>
      <div className="flex flex-wrap gap-2">
        {!editing ? <button type="button" className="sw-primary" onClick={() => setEditing(true)}>编辑布局</button> : <>
          <button type="button" className="sw-button" disabled={locked || !history.past.length} onClick={undo}>撤销</button>
          <button type="button" className="sw-button" disabled={locked || !history.future.length} onClick={redo}>重做</button>
          <button type="button" className="sw-button" disabled={locked} onClick={() => {
            if (dirty && !window.confirm('放弃所有未保存的布局修改？')) return
            setHistory({ past: [], present: base, future: [] }); setEditing(false); setValidation(''); write.edited()
          }}>放弃编辑</button>
        </>}
        <button type="button" className="sw-button" disabled={locked} onClick={() => {
          if (!dirty || window.confirm('重新加载会丢弃本地修改，是否继续？')) reload()
        }}>重新加载布局</button>
      </div>
      {notice && <p role="status">{notice}</p>}
      {validation && <p className="sw-error" role="alert">{validation}</p>}
      <RequestError error={write.error} />
      {Boolean(write.error) && <p>本地编辑已保留。若提示版本冲突，请先核对其他管理员的修改，再决定是否重新加载；重新加载不会自动合并。</p>}
    </div>
    {editing && <fieldset className="sw-card space-y-3" disabled={locked}>
      <legend className="font-semibold">编辑工具</legend>
      <label className="sw-field">上传或替换平面图<input type="file" accept="image/png,image/jpeg,image/webp" onChange={(event) => {
        const file = event.currentTarget.files?.[0]; event.currentTarget.value = ''; void replaceImage(file)
      }} /></label>
      <p className="sw-muted text-xs">PNG / JPEG / WebP，≤10 MiB、≤2000 万像素。替图保留标点，请核对预览。</p>
      <label className="sw-field">标点模式<select value={mode} onChange={(event) => setMode(event.target.value as typeof mode)}>
        <option value="select">选择 / 移动座位</option><option value="add">点击新增座位</option><option value="place">放置已有座位</option>
      </select></label>
      {mode === 'add' && <div className="grid gap-2 sm:grid-cols-3">
        <label className="flex items-center gap-2"><input type="checkbox" checked={auto} onChange={(event) => setAuto(event.target.checked)} />自动编号</label>
        {auto ? <>
          <label className="sw-field">编号前缀<input value={prefix} maxLength={31} onChange={(event) => setPrefix(event.target.value)} /></label>
          <label className="sw-field">下一编号<input type="number" min="0" step="1" value={start} onChange={(event) => setStart(event.target.value)} /></label>
          <label className="sw-field">数字位数<input type="number" min="1" max="12" step="1" value={digits} onChange={(event) => setDigits(event.target.value)} /></label>
        </> : <label className="sw-field">新座位名称<input maxLength={32} value={manual} onChange={(event) => setManual(event.target.value)} /></label>}
        <p className="sm:col-span-3">点击底图空白处新增；编号会跳过本区域已有名称。</p>
      </div>}
      {mode === 'place' && <label className="sw-field">待放置座位<select value={unplaced.some((item) => item.id === selected) ? selected : ''} onChange={(event) => setSelected(event.target.value)}>
        <option value="">请选择未定位座位</option>{unplaced.map((item) => <option key={item.id} value={item.id}>{item.label}</option>)}
      </select></label>}
    </fieldset>}
    <div className="sw-card">
      {decoding && <p role="status">正在校验图片…</p>}
      {!draft.image ? <p>此区域尚无平面图。进入编辑上传图片后即可标点；已有座位不会丢失。</p>
        : src && brokenSrc !== src ? <SeatPlan key={src} src={src} width={draft.image.width} height={draft.image.height} seats={draft.seats}
          editing selected={selected} disabled={locked} onSelect={setSelected} onImageError={() => setBrokenSrc(src)}
          onPlace={editing && mode !== 'select' && !locked ? place : undefined}
          onMove={editing && !locked ? (id, point) => changeSeat(id, point) : undefined} />
          : <p role="status">{src && brokenSrc === src ? '图片加载失败，可重试、替换图片或使用下方列表维护。' : '正在读取平面图…'}</p>}
      {'error' in image && <RequestError error={image.error} />}
      {draft.image && !draft.imageFile && <button type="button" className="sw-button" onClick={() => { setBrokenSrc(''); setImageRevision((value) => value + 1) }}>重试读取图片</button>}
    </div>
    <div className="sw-card">
      <h3 className="font-semibold">全部座位 / 精确定位</h3>
      <label className="sw-field">选择维护座位<select value={seat?.id ?? ''} disabled={locked} onChange={(event) => setSelected(event.target.value)}>
        <option value="">请选择座位</option>{draft.seats.map((item) => <option key={item.id} value={item.id}>{item.label}（{item.x == null ? '未定位' : '已定位'}，{item.status === 'ACTIVE' ? '启用' : '停用'}）</option>)}
      </select></label>
      {seat && <fieldset className="grid gap-3 sm:grid-cols-2" disabled={!editing || locked}>
        <label className="sw-field">座位名称<input value={seat.label} maxLength={32} onChange={(event) => changeSeat(seat.id, { label: event.target.value })} /></label>
        <p className="text-sm">重命名后，已有和历史预约显示新名称；请同步现场标识。不会改变座位 ID。</p>
        <label className="sw-field">水平位置（%）<input type="number" min="0" max="100" step="0.1" disabled={!draft.image}
          value={seat.x == null ? '' : Number((seat.x * 100).toFixed(3))} onChange={(event) => changeSeat(seat.id, {
            x: event.target.value === '' ? undefined : Number(event.target.value) / 100,
            y: event.target.value === '' ? undefined : seat.y ?? 0.5,
          })} /></label>
        <label className="sw-field">垂直位置（%）<input type="number" min="0" max="100" step="0.1" disabled={!draft.image}
          value={seat.y == null ? '' : Number((seat.y * 100).toFixed(3))} onChange={(event) => changeSeat(seat.id, {
            y: event.target.value === '' ? undefined : Number(event.target.value) / 100,
            x: event.target.value === '' ? undefined : seat.x ?? 0.5,
          })} /></label>
        <button type="button" className="sw-button" disabled={seat.x == null} onClick={() => changeSeat(seat.id, { x: undefined, y: undefined })}>移除标点（保留座位）</button>
        {!seat.existing && <button type="button" className="sw-button" onClick={() => {
          commit({ ...draft, seats: draft.seats.filter((item) => item.id !== seat.id) }); setSelected('')
        }}>删除未保存的新座位</button>}
      </fieldset>}
      {unplaced.length > 0 && <p className="sw-muted text-sm">未定位：{unplaced.map((item) => item.label).join('、')}</p>}
    </div>
    {editing && <div className="sw-card space-y-3">
      <label className="sw-field">布局维护理由<input maxLength={500} value={reason} disabled={locked} onChange={(event) => { setReason(event.target.value); write.edited() }} /></label>
      <button type="button" className="sw-primary" disabled={!dirty || locked} onClick={() => void save()}>{write.pending ? '正在整批保存…' : '保存布局'}</button>
      <p className="sw-muted text-sm">{dirty ? '有未保存修改。' : '没有未保存修改。'}保存成功后学生重新查询可见；失败不丢失当前编辑。</p>
    </div>}
    {blocker.state === 'blocked' && <LeavePrompt cancel={() => blocker.reset()} leave={() => blocker.proceed()} pending={write.pending} />}
  </section>
}

function LeavePrompt({ cancel, leave, pending }: { cancel: () => void; leave: () => void; pending: boolean }) {
  const dialog = useRef<HTMLDialogElement>(null)
  useEffect(() => { dialog.current?.showModal() }, [])
  return <dialog ref={dialog} aria-labelledby="leave-layout-title" className="sw-card fixed inset-0 m-auto max-w-md backdrop:bg-slate-900/40"
    onCancel={(event) => { event.preventDefault(); cancel() }}>
    <h3 id="leave-layout-title">布局尚未保存，确定离开？</h3>
    <p>离开会丢弃本地修改。</p>
    <button type="button" className="sw-button" autoFocus onClick={cancel}>继续编辑</button>
    <button type="button" className="sw-button" disabled={pending} onClick={leave}>放弃修改并离开</button>
  </dialog>
}
