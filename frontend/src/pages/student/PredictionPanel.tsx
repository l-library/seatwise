import { useCallback, useState } from 'react'
import { apiGet } from '../../api/client'
import type { components } from '../../api/schema'
import { authOptions } from '../../auth/session'
import { useQuery } from '../requestState'
import { displayClock, displayTime } from '../time'
import LongHorizonForecast from './LongHorizonForecast'
import { band, bandLabels, context, rankPredictions, ratio, readAlternatives, readPrediction, record, reliable, text, timestamp, type Prediction, type PredictionSearch } from './prediction'

type Alternative = components['schemas']['Alternative']
const reasons: Record<string, string> = {
  PREDICTION_DISABLED: '预测已关闭',
  COVERAGE_INSUFFICIENT: '本时段数据不足',
  MODEL_UNAVAILABLE: '预测暂不可用',
  NOT_READY: '本时段暂无预测',
}
function options(signal: AbortSignal, search: PredictionSearch) {
  return { ...authOptions(AbortSignal.any([signal, AbortSignal.timeout(5_000)])), pathParams: { zone_id: search.zoneId },
    query: { slot_start: search.start, duration_minutes: String(search.duration) } }
}
function Unavailable({ reason }: { reason?: string | null }) {
  return <div className="rounded-xl bg-canvas p-3" role="status"><p className="font-medium text-heading">{reason && Object.hasOwn(reasons, reason) ? reasons[reason] : '暂无预测'}</p></div>
}
function Metadata({ value }: { value: Pick<Prediction, 'feature_as_of' | 'model_version' | 'coverage' | 'proxy_metric' | 'context'> }) {
  const sources = value.context.data_sources.map((source) => source.includes('campus booking') ? '本馆预约汇总'
    : source.includes('KTH library occupancy') ? 'KTH图书馆占用数据'
    : source.includes('KTH term calendar') ? '校历' : source.includes('B1/B2') ? '停留与到场参数' : source)
  return <details className="break-words text-xs sw-muted"><summary className="sw-link">数据说明</summary>
    <div className="space-y-1 pt-2"><p>更新于 {displayTime(value.feature_as_of)}</p>
      <p>模型版本：{value.model_version}</p><p>数据覆盖：{Math.round(value.coverage * 100)}%</p>
      <p>数据类型：{value.proxy_metric ? '聚合估算' : '直接观测'}</p><p>来源：{sources.join('、')}</p>
    </div></details>
}
export function PredictionCard({ value, showProbability = true }: { value: Prediction | undefined; showProbability?: boolean }) {
  if (!value || !reliable(value)) return <Unavailable reason={value?.insufficient_reason} />
  return <div className="space-y-2">
    <p className="flex flex-wrap items-center gap-2 font-semibold text-heading">
      <span aria-hidden="true" className="tracking-widest text-brand">{{ LOW: '●○○', MEDIUM: '●●○', HIGH: '●●●' }[value.band]}</span>
      <span>{value.proxy_metric ? '估算' : ''}找座机会：{{ LOW: '较少', MEDIUM: '一般', HIGH: '较多' }[value.band]}</span>
      {showProbability && value.probability != null && <span className="rounded-full bg-brand-soft px-3 py-1 text-lg">{Math.round(value.probability * 100)}%</span>}
    </p>
    <p className="flex flex-wrap items-center gap-x-3 text-sm"><span className="font-medium text-heading">{value.zone.name}</span><span className="sw-muted">{displayClock(value.slot.start)}–{displayClock(value.slot.end)}</span></p>
    <p className="text-xs sw-muted">更新于 {displayTime(value.feature_as_of)}</p>
    <Metadata value={value} />
  </div>
}
function Forecast({ search }: { search: PredictionSearch }) {
  const load = useCallback(async (signal: AbortSignal) => Promise.all(Array.from({ length: 4 }, async (_, index) => {
    const next = { ...search, start: new Date(Date.parse(search.start) + (index + 1) * 1_800_000).toISOString() }
    try {
      const value = await apiGet('/zones/{zone_id}/find-seat-probability', options(signal, next))
      return { start: next.start, value: readPrediction(value, next) }
    } catch {
      return { start: next.start, value: undefined }
    }
  })), [search])
  const forecast = useQuery(load)
  return <div className="space-y-3 pt-3">

    {forecast.loading ? <p role="status">正在读取随后两小时预测…</p> : 'data' in forecast && <ul className="grid gap-3 sm:grid-cols-2">
      {forecast.data.map(({ start, value }) => <li className="rounded-xl border border-line p-3" key={start}>
        <h4 className="mb-2 font-medium text-heading">{displayTime(start)} 到达</h4><PredictionCard value={value} />
      </li>)}</ul>}
  </div>
}
function RegionRanking({ search, zones, current }: { search: PredictionSearch; zones: components['schemas']['ZoneRef'][]; current?: Prediction }) {
  const load = useCallback(async (signal: AbortSignal) => Promise.all(zones.map(async (zone) => {
    if (zone.id === search.zoneId) return { zone, value: current }
    try {
      const expected = { ...search, zoneId: zone.id }
      return { zone, value: readPrediction(await apiGet('/zones/{zone_id}/find-seat-probability', options(signal, expected)), expected) }
    } catch {
      return { zone, value: undefined }
    }
  })), [search, zones, current])
  const result = useQuery(load)
  const values = 'data' in result ? result.data : []
  const ranked = rankPredictions(values.flatMap(({ value }) => value ? [value] : []))
  const unranked = values.filter(({ zone }) => !ranked.some((item) => item.zone.id === zone.id))
  return <div className="space-y-3 pt-3">

    {result.loading ? <p role="status">正在比较区域…</p> : <>
      {!ranked.length && <p>区域比较更新中。</p>}
      <ol aria-label="区域找座概率排序" className="space-y-3">{ranked.map((value, index) => <li className="rounded-xl border border-line p-3" key={value.zone.id}>
        <h4 className="mb-2 flex flex-wrap items-baseline gap-x-2 font-medium text-heading"><span className="sw-muted text-xs">第 {index + 1} 位</span><span>{value.zone.name}</span></h4><PredictionCard value={value} />
      </li>)}</ol>
      {!!unranked.length && <><p className="text-xs sw-muted">其他区域</p>
        <ul aria-label="不参与排序的区域" className="space-y-3">{unranked.map(({ zone, value }) => <li className="rounded-xl border border-line p-3" key={zone.id}>
          <h4 className="mb-2 font-medium text-heading">{zone.name}</h4><PredictionCard value={value} />
        </li>)}</ul></>}
    </>}
  </div>
}
function Occupancy({ search }: { search: PredictionSearch }) {
  const to = new Date(Date.parse(search.start) + 7_200_000).toISOString()
  const load = useCallback(async (signal: AbortSignal) => {
    const data: unknown = await apiGet('/zones/{zone_id}/occupancy-timeline', { ...options(signal, search), query: { from: search.start, to } })
    const valid = record(data) && record(data.zone) && data.zone.id === search.zoneId && text(data.zone.name) &&
      timestamp(data.feature_as_of) && Date.parse(data.feature_as_of) <= Date.now() && text(data.model_version) &&
      ratio(data.coverage) && data.coverage >= 0.90 && data.available === true && data.insufficient_reason == null &&
      typeof data.proxy_metric === 'boolean' && context(data.context) && Array.isArray(data.series) && data.series.length === 4 &&
      data.series.every((point: unknown, index: number) => record(point) && timestamp(point.slot_start) &&
        Date.parse(point.slot_start) === Date.parse(search.start) + index * 1_800_000 && band(point.band) && ratio(point.coverage) && point.coverage >= 0.90)
    return valid ? data as components['schemas']['OccupancyTimeline'] : undefined
  }, [search, to])
  const result = useQuery(load)
  const timeline = 'data' in result ? result.data : undefined
  return <div className="space-y-2 pt-3">

    {result.loading ? <p role="status">正在读取区域占用趋势…</p> : !timeline ? <Unavailable /> : <>
      <p className="flex flex-wrap items-center gap-x-2"><span className="font-medium text-heading">{timeline.zone.name}</span><span className="sw-muted text-sm">{timeline.proxy_metric ? '估算占用' : '区域占用'}</span></p>
      <Metadata value={timeline} />
      <ul className="grid grid-cols-2 gap-2 sm:grid-cols-4">{timeline.series.map((point) => <li className="space-y-0.5 rounded-lg border border-line p-2" key={point.slot_start}>
        <span className="block sw-muted text-xs">{displayTime(point.slot_start)}</span>
        <span className="block font-medium text-heading">占用{bandLabels[point.band]}</span>
      </li>)}</ul>
    </>}
  </div>
}
export default function PredictionPanel({ search, zones, disabled, accept }: {
  search: PredictionSearch; zones: components['schemas']['ZoneRef'][]; disabled: boolean; accept: (item: Alternative) => void
}) {
  const [revision, setRevision] = useState(0)
  const [closed, setClosed] = useState(false)
  const [ignored, setIgnored] = useState<number[]>([])
  const [forecastOpen, setForecastOpen] = useState(false)
  const [occupancyOpen, setOccupancyOpen] = useState(false)
  const [weeklyOpen, setWeeklyOpen] = useState(false)
  const [rankingOpen, setRankingOpen] = useState(false)
  const load = useCallback(async (signal: AbortSignal) => readPrediction(
    await apiGet('/zones/{zone_id}/find-seat-probability', options(signal, search)), search,
  ), [search])
  const loadSuggestions = useCallback(async (signal: AbortSignal) => {
    const request = options(signal, search)
    return readAlternatives(await apiGet('/zones/{zone_id}/alternatives', { ...request, query: { ...request.query, limit: '3' } }), search.duration)
  }, [search])
  const prediction = useQuery(load, revision)
  const suggestions = useQuery(loadSuggestions, revision)
  const value = 'data' in prediction ? prediction.data : undefined
  const items = value && reliable(value) && 'data' in suggestions ? suggestions.data : []
  const visible = items.map((item, index) => ({ item, index })).filter(({ index }) => !ignored.includes(index))
  return <section className="sw-card" aria-labelledby="prediction-title">
    <div className="flex flex-wrap items-center justify-between gap-2"><h2 id="prediction-title" className="sw-title">找座参考</h2>
      <button type="button" className="sw-button" disabled={prediction.loading || suggestions.loading || disabled} onClick={() => {
        setIgnored([]); setRevision((previous) => previous + 1)
      }}>重新读取预测</button></div>
    {prediction.loading ? <p role="status">正在读取预测…</p> : <PredictionCard value={value} />}
    {!closed && <section className="space-y-3 border-t border-line pt-3" aria-labelledby="suggestions-title">
      <div className="flex items-center justify-between gap-2"><h3 id="suggestions-title" className="font-semibold text-heading">错峰／换区建议</h3>
        <button type="button" className="sw-button" onClick={() => setClosed(true)}>关闭建议</button></div>
      {suggestions.loading ? <p role="status">正在读取建议…</p> : !visible.length ? <p className="sw-muted">暂无换区建议。</p> :
        <ul className="grid gap-3 lg:grid-cols-3">{visible.map(({ item, index }) => <li className="min-w-0 space-y-3 rounded-xl border border-line p-3" key={index}>
          <PredictionCard value={item} showProbability={false} />
          <p>步行约 {item.walking_minutes} 分钟</p><p className="break-words text-sm">依据：{item.reason}</p>
          <div className="flex flex-wrap gap-2"><button type="button" className="sw-primary" disabled={disabled} onClick={() => accept(item)}>接受建议：{item.zone.name}</button>
            <button type="button" className="sw-button" onClick={() => setIgnored((previous) => [...previous, index])}>忽略建议：{item.zone.name}</button></div>
        </li>)}</ul>}
    </section>}
    {closed && <button type="button" className="sw-button" onClick={() => setClosed(false)}>显示建议</button>}
    <details onToggle={(event) => setRankingOpen(event.currentTarget.open)}><summary className="sw-link py-2">查看更可能有座的区域排序</summary>{rankingOpen && <RegionRanking key={revision} search={search} zones={zones} current={value} />}</details>
    <details onToggle={(event) => setForecastOpen(event.currentTarget.open)}><summary className="sw-link py-2">查看随后两小时找座预测</summary>{forecastOpen && <Forecast key={revision} search={search} />}</details>
    <details onToggle={(event) => setOccupancyOpen(event.currentTarget.open)}><summary className="sw-link py-2">查看区域占用趋势</summary>{occupancyOpen && <Occupancy key={revision} search={search} />}</details>
    <details onToggle={(event) => setWeeklyOpen(event.currentTarget.open)}><summary className="sw-link py-2">查看一周找座预测</summary>{weeklyOpen && <LongHorizonForecast key={revision} zoneId={search.zoneId} />}</details>
  </section>
}
