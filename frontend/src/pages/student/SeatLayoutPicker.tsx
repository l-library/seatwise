import { useCallback, useState, type ReactNode } from 'react'
import { apiGet, apiGetSeatLayoutImage } from '../../api/client'
import type { components } from '../../api/schema'
import { authOptions } from '../../auth/session'
import SeatPlan from '../../components/SeatPlan'
import { useObjectUrl } from '../../components/useObjectUrl'
import { useQuery } from '../requestState'

type Seat = components['schemas']['Seat']

export default function SeatLayoutPicker({ zoneId, seats, selected, disabled, select, list }: {
  zoneId: string; seats: Seat[]; selected?: string; disabled: boolean; select: (seat: Seat) => void; list: ReactNode
}) {
  const [showList, setShowList] = useState(false)
  const [revision, setRevision] = useState(0)
  const [brokenSrc, setBrokenSrc] = useState('')
  const load = useCallback(async (signal: AbortSignal) => {
    const layout = await apiGet('/zones/{zone_id}/layout', { ...authOptions(signal), pathParams: { zone_id: zoneId } })
    if (!Number.isSafeInteger(layout.version) || !Array.isArray(layout.seats)) throw new Error('布局响应格式不正确。')
    const image = layout.image ? await apiGetSeatLayoutImage(zoneId, layout.version, authOptions(signal)) : undefined
    return { layout, image }
  }, [zoneId])
  const result = useQuery(load, revision)
  const data = 'data' in result ? result.data : undefined
  const src = useObjectUrl(data?.image)
  const ready = Boolean(src && src !== brokenSrc && data?.layout.image)
  const positions = new Map(data?.layout.seats.map((seat) => [seat.id, seat]))
  const unplaced = seats.filter((seat) => positions.get(seat.id)?.x == null)
  const placed = seats.map((seat) => ({ ...seat, x: positions.get(seat.id)?.x, y: positions.get(seat.id)?.y }))
  function choose(id: string) {
    const seat = seats.find((item) => item.id === id && item.status === 'AVAILABLE')
    if (seat && !disabled) select(seat)
  }
  return <div className="space-y-3">
    {ready && <div className="flex gap-2" aria-label="选座视图">
      <button type="button" className="sw-button" aria-pressed={!showList} onClick={() => setShowList(false)}>平面图</button>
      <button type="button" className="sw-button" aria-pressed={showList} onClick={() => setShowList(true)}>完整座位列表</button>
    </div>}
    {ready && !showList && data?.layout.image && src ? <>
      <SeatPlan src={src} width={data.layout.image.width} height={data.layout.image.height} seats={placed} selected={selected}
        disabled={disabled} onSelect={choose} onImageError={() => setBrokenSrc(src)} />
      {unplaced.length > 0 && <div>
        <h3 className="font-semibold">未定位座位</h3>
        <ul aria-label="未定位座位列表" className="flex flex-wrap gap-2">{unplaced.map((seat) => <li key={seat.id}>
          <button type="button" className="sw-button" disabled={disabled || seat.status !== 'AVAILABLE'} aria-pressed={selected === seat.id}
            aria-label={`${seat.label}，${seat.status === 'AVAILABLE' ? '可预约' : seat.status === 'BOOKED' ? '已占用' : '暂不可用'}`}
            onClick={() => choose(seat.id)}><span>{seat.label}</span><span className="sw-muted text-xs font-normal">{seat.status === 'AVAILABLE' ? '可预约' : seat.status === 'BOOKED' ? '已占用' : '暂不可用'}</span></button>
        </li>)}</ul>
      </div>}
    </> : <>
      {result.loading && <p className="sw-muted text-xs" role="status">正在读取平面图…</p>}
      {('error' in result || Boolean(src && src === brokenSrc)) && <p className="sw-muted text-xs" role="status">平面图加载失败。
        <button type="button" className="sw-button ml-2" onClick={() => { setBrokenSrc(''); setRevision((value) => value + 1) }}>重试平面图</button>
      </p>}
      {data && !data.layout.image && <p className="sw-muted text-xs">列表选座</p>}
      {list}
    </>}
  </div>
}
