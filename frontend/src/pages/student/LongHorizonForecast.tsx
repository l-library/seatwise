import { useCallback, useState } from 'react'
import { apiGet } from '../../api/client'
import { authOptions } from '../../auth/session'
import { useQuery } from '../requestState'
import { displayClock, displayTime, shiftDate } from '../time'
import { pointsForDate, readLongHorizonForecast } from './longHorizon'

const percent = (value: number) => `${Math.round(value * 100)}%`
const reasons: Record<string, string> = {
  PREDICTION_DISABLED: '预测已关闭', COVERAGE_INSUFFICIENT: '一周预测数据不足',
  MODEL_UNAVAILABLE: '一周预测暂不可用', NOT_READY: '暂无一周预测',
}
export default function LongHorizonForecast({ zoneId }: { zoneId: string }) {
  const [revision, setRevision] = useState(0)
  const [day, setDay] = useState(0)
  const [hour, setHour] = useState(10)
  const load = useCallback(async (signal: AbortSignal) => readLongHorizonForecast(
    await apiGet('/zones/{zone_id}/long-horizon-forecast', {
      ...authOptions(AbortSignal.any([signal, AbortSignal.timeout(5_000)])),
      pathParams: { zone_id: zoneId }, query: { days: '7', granularity: 'hour' },
    }), zoneId,
  ), [zoneId])
  const result = useQuery(load, revision)
  const data = 'data' in result ? result.data : undefined
  const value = data?.available ? data : undefined
  const date = value ? shiftDate(value.target_start, day) : undefined
  const points = value && date ? pointsForDate(value, date) : []
  const selected = points[hour]
  return <section className="space-y-3 pt-3" aria-label="一周找座预测">
    <div className="flex flex-wrap items-center justify-between gap-2">
      <h3 className="font-semibold text-heading">一周找座预测</h3>
      <button type="button" className="sw-button" disabled={result.loading} onClick={() => setRevision((previous) => previous + 1)}>重新读取一周预测</button>
    </div>
    {result.loading ? <p role="status">正在读取一周预测…</p> : 'error' in result ? <p role="alert">一周预测读取失败，请重试。</p> : !value ?
      <p role="status">{data?.insufficient_reason && Object.hasOwn(reasons, data.insufficient_reason) ? reasons[data.insufficient_reason] : '一周预测数据暂不可用'}</p> : <>
        <p className="text-sm"><span className="font-medium text-heading">{value.zone.name}</span> · {value.target_start} 至 {shiftDate(value.target_start, 6)}<span className="sw-muted"> · 上海时间</span></p>
        <p className="text-xs sw-muted">基于截至 {value.anchor_date} 的历史数据</p>
        <div className="flex flex-wrap gap-2" role="group" aria-label="预测日期">
          {Array.from({ length: 7 }, (_, index) => <button type="button" key={index} aria-pressed={day === index}
            className={day === index ? 'sw-primary' : 'sw-button'} onClick={() => setDay(index)}>
            第 {index + 1} 天 {shiftDate(value.target_start, index)}
          </button>)}
        </div>
        <section className="space-y-2 rounded-xl border border-line p-3" aria-label="选中时刻预测" aria-live="polite">
          <h4 className="font-medium text-heading">{date} {String(hour).padStart(2, '0')}:00</h4>
          {!selected ? <p>暂无数据</p> : <>
            <dl className="grid grid-cols-3 items-end gap-2 text-sm">
              <div><dt className="sw-muted">预计占用（P50）</dt><dd className="text-3xl font-semibold text-brand">{percent(selected.p50)}</dd></div>
              <div><dt className="sw-muted">找座概率</dt><dd className="text-base font-medium text-heading">{percent(selected.find_seat_probability)}</dd></div>
              <div><dt className="sw-muted">占用 P90</dt><dd className="text-base font-medium text-heading">{percent(selected.p90)}</dd></div>
            </dl>
            <p className="text-xs sw-muted">找座机会：{{ LOW: '较少', MEDIUM: '一般', HIGH: '较多' }[selected.band]}</p>
          </>}
        </section>
        <h4 className="font-medium text-heading">每小时预计占用</h4>
        <div className="grid grid-cols-2 gap-2 sm:grid-cols-4 lg:grid-cols-6" role="group" aria-label="预测小时">
          {points.map((point, index) => <button type="button" key={index} aria-pressed={hour === index}
            aria-label={`${String(index).padStart(2, '0')}:00${point ? ` 预计占用 ${percent(point.p50)} 找座概率 ${percent(point.find_seat_probability)} 占用 P90 ${percent(point.p90)}` : ' 暂无数据'}`}
            className={`min-w-0 space-y-1 rounded-xl border p-3 text-left ${hour === index ? 'border-brand bg-brand-soft' : 'border-line'}`}
            onClick={() => setHour(index)}>
            <span className="block font-medium text-heading">{point ? displayClock(point.slot_start) : `${String(index).padStart(2, '0')}:00`}</span>
            {!point ? <span className="block text-sm sw-muted">暂无数据</span> : <>
              <span className="block text-xs sw-muted">预计占用 <span className="text-xl font-semibold text-brand">{percent(point.p50)}</span></span>
              <span aria-hidden="true" className="block h-1 overflow-hidden rounded bg-canvas"><span className="block h-full bg-brand" style={{ width: percent(point.p50) }} /></span>
              <span className="block text-xs sw-muted">找座概率 {percent(point.find_seat_probability)}</span>
              <span className="block text-xs sw-muted">占用 P90 {percent(point.p90)}</span>
            </>}
          </button>)}
        </div>
        <details className="break-words text-xs sw-muted"><summary className="sw-link">数据详情</summary>
          <div className="space-y-1 pt-2">
            <p>基线来源：{value.baseline_source}</p><p>指标口径：代理指标</p>
            <p>锚点日期：{value.anchor_date}</p><p>数据截至：{displayTime(value.feature_as_of)}</p>
            <p>数据覆盖：{percent(value.coverage)}</p><p>占用模型：{value.occupancy_model_version}</p>
            <p>找座模型：{value.find_seat_model_version}</p><p>计算方式：{value.method}</p>
          </div>
        </details>
      </>}
  </section>
}
