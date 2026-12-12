import { useCallback, useState } from 'react'
import { apiGet } from '../../api/client'
import type { components } from '../../api/schema'
import { authOptions } from '../../auth/session'
import { useQuery } from '../requestState'
import { displayClock, displayDate, displayTime } from '../time'
import { band, bandLabels, context, rankPredictions, ratio, readAlternatives, readPrediction, record, reliable, text, timestamp, type Prediction, type PredictionSearch } from './prediction'

type Alternative = components['schemas']['Alternative']
const reasons: Record<string, string> = {
  PREDICTION_DISABLED: '预测已关闭，仍可查看座位并预约。',
  COVERAGE_INSUFFICIENT: '数据覆盖不足，请以座位图为准。',
  MODEL_UNAVAILABLE: '模型数据更新中，请以座位图为准。',
  NOT_READY: '预测尚未准备好，请以座位图为准。',
}
function options(signal: AbortSignal, search: PredictionSearch) {
  return { ...authOptions(AbortSignal.any([signal, AbortSignal.timeout(5_000)])), pathParams: { zone_id: search.zoneId },
    query: { slot_start: search.start, duration_minutes: String(search.duration) } }
}
function Unavailable({ reason }: { reason?: string | null }) {
  return <div className="rounded-xl bg-canvas p-3" role="status"><p className="font-medium text-heading">暂无可靠预测</p>
    <p className="sw-muted text-xs">{reason && Object.hasOwn(reasons, reason) ? reasons[reason] : '预测口径不完整或服务暂不可用，请以座位图为准。'}</p></div>
}
function Metadata({ value }: { value: Prediction }) {
  return <div className="space-y-1 break-words text-xs sw-muted">
    <p>{value.zone.name} · {displayTime(value.slot.start)} – {displayDate(value.slot.start) !== displayDate(value.slot.end) && `${displayDate(value.slot.end)} `}{displayClock(value.slot.end)}</p>
    <p>数据时间：{displayTime(value.feature_as_of)} · 模型：{value.model_version} · 覆盖率：{Math.round(value.coverage * 100)}%</p>
    {value.proxy_metric && <p className="font-medium text-heading">估算／代理口径：含 WiFi、门禁或传感器推断特征，不等于座位实际占用。</p>}
    <p>数据来源：{value.context.data_sources.join('、')}</p><p>假设：{value.context.assumptions}</p>
  </div>
}
export function PredictionCard({ value, showProbability = true }: { value: Prediction | undefined; showProbability?: boolean }) {
  if (!value || !reliable(value)) return <Unavailable reason={value?.insufficient_reason} />
  return <div className="space-y-2">
    <p className="flex flex-wrap items-center gap-2 font-semibold text-heading">
      <span aria-hidden="true" className="tracking-widest text-brand">{{ LOW: '●○○', MEDIUM: '●●○', HIGH: '●●●' }[value.band]}</span>
      <span>置信分档：{bandLabels[value.band]}</span>
      {showProbability && value.probability != null && <span className="rounded-full bg-brand-soft px-3 py-1 text-lg">{Math.round(value.probability * 100)}%</span>}
    </p>
    {value.probability == null && <p className="text-xs sw-muted">仅提供分档，暂无通过校准闸门的数值预测。</p>}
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
    <p className="text-xs sw-muted">每半小时一个到达时点，预约时长沿用当前条件；预测不是有座保证。</p>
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
    <p className="text-xs sw-muted">仅按同模型、同数据时间与同时段的可靠概率降序排列；分档不是成功率，不参与排序。</p>
    {result.loading ? <p role="status">正在比较区域…</p> : <>
      {!ranked.length && <p>暂无至少两个同口径的可靠数字预测，暂不排序。</p>}
      <ol aria-label="区域找座概率排序" className="space-y-3">{ranked.map((value, index) => <li className="rounded-xl border border-line p-3" key={value.zone.id}>
        <h4 className="mb-2 font-medium text-heading">第 {index + 1} 位 · {value.zone.name}</h4><PredictionCard value={value} />
      </li>)}</ol>
      {!!unranked.length && <><p className="text-xs sw-muted">以下区域预测缺失、仅有分档或口径不同，不参与比较。</p>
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
    <p className="text-xs sw-muted">区域占用分档，不是找座成功率，也不代表单个座位状态。</p>
    {result.loading ? <p role="status">正在读取区域占用趋势…</p> : !timeline ? <Unavailable /> : <>
      <p>{timeline.zone.name} · 模型：{timeline.model_version}</p>
      <p className="text-xs sw-muted">数据时间：{displayTime(timeline.feature_as_of)} · 覆盖率：{Math.round(timeline.coverage * 100)}%</p>
      {timeline.proxy_metric && <p>估算／代理口径，不等于座位实际占用。</p>}
      <p className="text-xs sw-muted">数据来源：{timeline.context.data_sources.join('、')} · 假设：{timeline.context.assumptions}</p>
      <ul className="grid grid-cols-2 gap-2 sm:grid-cols-4">{timeline.series.map((point) => <li className="rounded-lg border border-line p-2" key={point.slot_start}>
        {displayTime(point.slot_start)} · 占用{bandLabels[point.band]}<span className="block text-xs sw-muted">覆盖率：{Math.round(point.coverage * 100)}%</span>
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
    <p className="text-xs sw-muted">预测仅作参考，预约以实时座位与确定性规则为准。</p>
    {prediction.loading ? <p role="status">正在读取预测，不影响查看座位…</p> : <PredictionCard value={value} />}
    {!closed && <section className="space-y-3 border-t border-line pt-3" aria-labelledby="suggestions-title">
      <div className="flex items-center justify-between gap-2"><h3 id="suggestions-title" className="font-semibold text-heading">错峰／换区建议</h3>
        <button type="button" className="sw-button" onClick={() => setClosed(true)}>关闭建议</button></div>
      {suggestions.loading ? <p role="status">正在读取建议…</p> : !visible.length ? <p className="sw-muted">暂无可靠建议，可继续按当前条件选座。</p> :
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
    <details onToggle={(event) => setOccupancyOpen(event.currentTarget.open)}><summary className="sw-link py-2">查看区域占用趋势（D1）</summary>{occupancyOpen && <Occupancy key={revision} search={search} />}</details>
  </section>
}
