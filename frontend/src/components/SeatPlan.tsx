import { useEffect, useRef, useState, type PointerEvent } from 'react'

export type PlanSeat = { id: string; label: string; x?: number; y?: number; status: string }
type Point = { x: number; y: number }
type View = Point & { zoom: number }
const clamp = (n: number) => Math.min(1, Math.max(0, n))
const limitZoom = (n: number) => Math.min(6, Math.max(1, n))
const MARKER_SIZE = 24
const MARKER_GAP = 4
const MAP_GUTTER = 40
const MIN_MAP_WIDTH = 300

function floorMapMinWidth(seats: PlanSeat[], aspect: number): number {
  const points = seats.filter((seat): seat is PlanSeat & { x: number; y: number } =>
    Number.isFinite(seat.x) && Number.isFinite(seat.y))
  let requiredFitWidth = 0
  for (let i = 0; i < points.length; i += 1) {
    for (let j = i + 1; j < points.length; j += 1) {
      const dx = Math.abs(points[i].x - points[j].x)
      const dy = Math.abs(points[i].y - points[j].y)
      const horizontal = dx > 0 ? (MARKER_SIZE + MARKER_GAP) / dx : Infinity
      const vertical = dy > 0 ? (MARKER_SIZE + MARKER_GAP) * aspect / dy : Infinity
      const needed = Math.min(horizontal, vertical)
      if (Number.isFinite(needed)) requiredFitWidth = Math.max(requiredFitWidth, needed)
    }
  }
  return Math.min(1200, Math.max(MIN_MAP_WIDTH, Math.ceil(requiredFitWidth - 1e-6) + MAP_GUTTER))
}

export default function SeatPlan({ src, width, height, seats, selected, onSelect, onPlace, onMove, onImageError, disabled = false, editing = false }: {
  src: string; width: number; height: number; seats: PlanSeat[]; selected?: string
  onSelect: (id: string) => void; onPlace?: (point: Point) => void
  onMove?: (id: string, point: Point) => void; onImageError?: () => void; disabled?: boolean; editing?: boolean
}) {
  const viewport = useRef<HTMLDivElement>(null)
  const plane = useRef<HTMLDivElement>(null)
  const pointers = useRef(new Map<number, Point>())
  const gesture = useRef<{ start: Point; seat?: string; moved: boolean; multiple: boolean }>(undefined)
  const [size, setSize] = useState({ width: 800, height: 480 })
  const [naturalSize, setNaturalSize] = useState<{ width: number; height: number }>()
  const [view, setView] = useState<View>({ x: 0, y: 0, zoom: 1 })
  const [drag, setDrag] = useState<{ id: string; point: Point }>()
  const dragRef = useRef<typeof drag>(undefined)
  const aspect = naturalSize ? naturalSize.width / naturalSize.height : width / height
  const fitWidth = Math.min(Math.max(1, size.width - 40), Math.max(1, size.height - 40) * aspect)
  const fitHeight = fitWidth / aspect
  const left = (size.width - fitWidth) / 2
  const top = (size.height - fitHeight) / 2
  const minMapWidth = floorMapMinWidth(seats, aspect)
  const minMapHeight = Math.max(320, Math.ceil((minMapWidth - MAP_GUTTER) / aspect + MAP_GUTTER))

  useEffect(() => {
    if (!viewport.current || typeof ResizeObserver === 'undefined') return
    const observer = new ResizeObserver(([entry]) => {
      if (entry.contentRect.width > 0 && entry.contentRect.height > 0) {
        setSize({ width: entry.contentRect.width, height: entry.contentRect.height })
      }
    })
    observer.observe(viewport.current)
    return () => observer.disconnect()
  }, [])

  function local(event: PointerEvent): Point {
    const rect = viewport.current!.getBoundingClientRect()
    return { x: event.clientX - rect.left, y: event.clientY - rect.top }
  }
  function normalized(event: PointerEvent): Point {
    const rect = plane.current!.getBoundingClientRect()
    return { x: clamp((event.clientX - rect.left) / rect.width), y: clamp((event.clientY - rect.top) / rect.height) }
  }
  function down(event: PointerEvent<HTMLDivElement>) {
    if (event.button !== 0 && event.pointerType !== 'touch') return
    const point = local(event)
    pointers.current.set(event.pointerId, point)
    event.currentTarget.setPointerCapture?.(event.pointerId)
    if (pointers.current.size === 1) {
      const button = (event.target as HTMLElement).closest<HTMLElement>('[data-seat]')
      const id = button?.dataset.seat
      if (id && !disabled && !button?.hasAttribute('disabled')) onSelect(id)
      gesture.current = { start: point, seat: id, moved: false, multiple: false }
    } else {
      if (gesture.current) gesture.current.multiple = true
      setDrag(undefined)
      dragRef.current = undefined
    }
  }
  function move(event: PointerEvent<HTMLDivElement>) {
    if (!pointers.current.has(event.pointerId)) return
    const previous = [...pointers.current.values()]
    const point = local(event)
    const old = pointers.current.get(event.pointerId)!
    pointers.current.set(event.pointerId, point)
    const current = [...pointers.current.values()]
    const active = gesture.current
    if (!active) return
    if (Math.hypot(point.x - active.start.x, point.y - active.start.y) > 5) active.moved = true
    if (previous.length === 2 && current.length === 2) {
      const center = (points: Point[]) => ({ x: (points[0].x + points[1].x) / 2, y: (points[0].y + points[1].y) / 2 })
      const distance = (points: Point[]) => Math.hypot(points[0].x - points[1].x, points[0].y - points[1].y)
      const a = center(previous), b = center(current)
      const ratio = distance(current) / Math.max(1, distance(previous))
      setView((value) => {
        const zoom = limitZoom(value.zoom * ratio)
        return { zoom, x: b.x - left - (a.x - left - value.x) * zoom / value.zoom,
          y: b.y - top - (a.y - top - value.y) * zoom / value.zoom }
      })
    } else if (active.seat && onMove && !disabled && !active.multiple) {
      const next = { id: active.seat, point: normalized(event) }
      dragRef.current = next
      setDrag(next)
    } else if (!active.seat || active.multiple) {
      setView((value) => ({ ...value, x: value.x + point.x - old.x, y: value.y + point.y - old.y }))
    }
  }
  function up(event: PointerEvent<HTMLDivElement>, cancelled = false) {
    const active = gesture.current
    if (!pointers.current.delete(event.pointerId) || !active) return
    if (pointers.current.size) return
    if (!cancelled && !active.multiple) {
      if (dragRef.current && active.moved) onMove?.(dragRef.current.id, dragRef.current.point)
      else if (!active.seat && !active.moved && !disabled && onPlace) {
        const rect = plane.current!.getBoundingClientRect()
        if (event.clientX >= rect.left && event.clientX <= rect.right && event.clientY >= rect.top && event.clientY <= rect.bottom) {
          onPlace(normalized(event))
        }
      }
    }
    gesture.current = undefined
    dragRef.current = undefined
    setDrag(undefined)
  }
  function zoomBy(factor: number) {
    setView((value) => {
      const zoom = limitZoom(value.zoom * factor)
      return { zoom, x: size.width / 2 - left - (size.width / 2 - left - value.x) * zoom / value.zoom,
        y: size.height / 2 - top - (size.height / 2 - top - value.y) * zoom / value.zoom }
    })
  }

  return <div className="space-y-2">
    <div className="flex flex-wrap items-center gap-2" aria-label="平面图视图控制">
      <button type="button" className="sw-button" onClick={() => zoomBy(1.4)} disabled={view.zoom >= 6}>放大</button>
      <button type="button" className="sw-button" onClick={() => zoomBy(1 / 1.4)} disabled={view.zoom <= 1}>缩小</button>
      <button type="button" className="sw-button" onClick={() => setView({ x: 0, y: 0, zoom: 1 })}>适应画面</button>
      <span className="sw-muted text-xs">{Math.round(view.zoom * 100)}%</span>
      <span className="sw-muted text-xs">双指缩放 / 拖动空白平移</span>
    </div>
    <div className="overflow-x-auto rounded-xl border border-line">
      <div ref={viewport} role="region" aria-label="座位平面图" className="relative overflow-hidden bg-slate-100"
        style={{ height: 'min(60vh, 540px)', minHeight: minMapHeight, minWidth: minMapWidth, touchAction: 'none' }}
        onPointerDown={down} onPointerMove={move} onPointerUp={(event) => up(event)} onPointerCancel={(event) => up(event, true)} onLostPointerCapture={(event) => up(event, true)}>
        <div ref={plane} style={{ position: 'absolute', width: fitWidth, height: fitHeight, left: left + view.x, top: top + view.y,
          transform: `scale(${view.zoom})`, transformOrigin: '0 0' }}>
          <img src={src} alt="区域平面图" draggable={false} onError={onImageError} className="h-full w-full select-none" onLoad={(event) => {
            const { naturalWidth, naturalHeight } = event.currentTarget
            if (naturalWidth && naturalHeight) setNaturalSize({ width: naturalWidth, height: naturalHeight })
          }} />
          {seats.filter((seat) => seat.x != null && seat.y != null).map((seat) => {
            const point = drag?.id === seat.id ? drag.point : { x: seat.x!, y: seat.y! }
            const unavailable = !editing && seat.status !== 'AVAILABLE'
            const status = editing ? seat.status === 'ACTIVE' ? '启用' : '停用'
              : seat.status === 'AVAILABLE' ? '可预约' : seat.status === 'BOOKED' ? '已占用' : '暂不可用'
            const state = selected === seat.id ? 'selected'
              : editing ? seat.status === 'ACTIVE' ? 'available' : 'unavailable'
              : seat.status === 'AVAILABLE' ? 'available' : seat.status === 'BOOKED' ? 'occupied' : 'unavailable'
            return <button key={seat.id} data-seat={seat.id} data-state={state} data-label={seat.label} className="sw-seat-marker"
              type="button" title={`${seat.label}，${status}`} disabled={disabled || unavailable}
              aria-label={`${seat.label}，${status}`} aria-pressed={selected === seat.id}
              onClick={() => onSelect(seat.id)}
              onKeyDown={(event) => {
                if (!onMove || disabled || !['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown'].includes(event.key)) return
                event.preventDefault()
                const step = event.shiftKey ? 0.02 : 0.005
                onMove(seat.id, { x: clamp(seat.x! + (event.key === 'ArrowLeft' ? -step : event.key === 'ArrowRight' ? step : 0)),
                  y: clamp(seat.y! + (event.key === 'ArrowUp' ? -step : event.key === 'ArrowDown' ? step : 0)) })
              }}
              style={{ position: 'absolute', left: `${point.x * 100}%`, top: `${point.y * 100}%`,
                transform: `translate(-50%, -50%) scale(${1 / view.zoom})` }} />
          })}
        </div>
      </div>
    </div>
    {editing && <p className="sw-muted text-xs">选中座位后可拖动；键盘方向键微调，Shift 加速。也可用下方百分比坐标定位。</p>}
  </div>
}
