import type { components } from '../../api/schema'
import { displayClock, shiftDate } from '../time'
import { band, ratio, record, text, timestamp } from './prediction'

type Forecast = components['schemas']['LongHorizonForecast']
export type AvailableForecast = Forecast & {
  available: true; target_start: string; anchor_date: string; feature_as_of: string; coverage: number
  demand_model_version: string; find_seat_model_version: string
}
type UnavailableForecast = { available: false; insufficient_reason?: Forecast['insufficient_reason'] }
const date = (value: unknown): value is string => typeof value === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(value) &&
  Number.isFinite(Date.parse(value)) && new Date(value).toISOString().slice(0, 10) === value
const nonnegative = (value: unknown): value is number => typeof value === 'number' && Number.isFinite(value) && value >= 0

export function readLongHorizonForecast(value: unknown, zoneId: string): AvailableForecast | UnavailableForecast | undefined {
  if (!record(value) || !record(value.zone) || value.zone.id !== zoneId || !text(value.zone.name) ||
    value.horizon_days !== 7 || value.granularity !== 'hour' || value.proxy_metric !== true ||
    !text(value.baseline_source) || !text(value.method) || typeof value.available !== 'boolean' ||
    (value.insufficient_reason != null && (typeof value.insufficient_reason !== 'string' ||
      !['PREDICTION_DISABLED', 'COVERAGE_INSUFFICIENT', 'MODEL_UNAVAILABLE', 'NOT_READY'].includes(value.insufficient_reason)))) return
  // Drop every numeric field from unavailable responses, even if the server left stale values.
  if (!value.available) return { available: false, insufficient_reason: value.insufficient_reason as Forecast['insufficient_reason'] }
  if (value.insufficient_reason != null || !ratio(value.coverage) || value.coverage < 0.90 ||
    !date(value.anchor_date) || !date(value.target_start) || value.target_start !== shiftDate(value.anchor_date, 1) ||
    !timestamp(value.feature_as_of) || Date.parse(value.feature_as_of) > Date.now() ||
    !text(value.demand_model_version) || !text(value.find_seat_model_version) ||
    !nonnegative(value.anchor_mean_demand) || value.anchor_mean_demand === 0 ||
    !Array.isArray(value.demand_ratios) || value.demand_ratios.length !== 7 ||
    !Array.isArray(value.series) || value.series.length > 168 ||
    (value.data_notes !== undefined && (!Array.isArray(value.data_notes) || !value.data_notes.every(text)))) return
  const start = value.target_start
  if (!value.demand_ratios.every((item: unknown, index: number) => record(item) && item.target_date === shiftDate(start, index) &&
    nonnegative(item.p50_ratio) && nonnegative(item.p90_ratio) && item.p50_ratio <= item.p90_ratio)) return
  const seen = new Set<number>()
  const from = Date.parse(`${start}T00:00:00+08:00`)
  const to = Date.parse(`${shiftDate(start, 7)}T00:00:00+08:00`)
  if (!value.series.every((point: unknown) => {
    if (!record(point) || !timestamp(point.slot_start) || !Number.isInteger(point.hour) || Number(point.hour) < 0 || Number(point.hour) > 23 ||
      displayClock(point.slot_start) !== `${String(point.hour).padStart(2, '0')}:00` ||
      !ratio(point.p50) || !ratio(point.p90) || point.p50 > point.p90 || !ratio(point.find_seat_probability) || !band(point.band) ||
      !ratio(point.baseline_p50) || !ratio(point.baseline_p90) || point.baseline_p50 > point.baseline_p90 || !nonnegative(point.baseline_capacity)) return false
    const time = Date.parse(point.slot_start)
    if (time < from || time >= to || time % 3_600_000 !== 0 || seen.has(time)) return false
    seen.add(time)
    return true
  })) return
  return value as AvailableForecast
}

export function pointsForDate(value: AvailableForecast, date: string) {
  const points = new Map(value.series.map((point) => [Date.parse(point.slot_start), point]))
  const start = Date.parse(`${date}T00:00:00+08:00`)
  return Array.from({ length: 24 }, (_, hour) => points.get(start + hour * 3_600_000))
}
