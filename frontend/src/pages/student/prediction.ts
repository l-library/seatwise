import type { components } from '../../api/schema'

export type Prediction = components['schemas']['Prediction']
export type PredictionSearch = { zoneId: string; start: string; duration: number }
export const bandLabels = { LOW: '低', MEDIUM: '中', HIGH: '高' }
export const record = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value)
export const text = (value: unknown): value is string => typeof value === 'string' && value.trim().length > 0
export const ratio = (value: unknown): value is number => typeof value === 'number' && Number.isFinite(value) && value >= 0 && value <= 1
export const band = (value: unknown): value is Prediction['band'] => value === 'LOW' || value === 'MEDIUM' || value === 'HIGH'
export function timestamp(value: unknown): value is string {
  if (typeof value !== 'string' || !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$/.test(value) || !Number.isFinite(Date.parse(value))) return false
  const date = value.slice(0, 10)
  return new Date(`${date}T00:00:00Z`).toISOString().slice(0, 10) === date
}
export function context(value: unknown): value is Prediction['context'] {
  return record(value) && Array.isArray(value.data_sources) && value.data_sources.length > 0 && value.data_sources.every(text) && text(value.assumptions)
}

// Generated types cannot validate a network response or bind it to the current query.
export function readPrediction(value: unknown, expected?: PredictionSearch): Prediction | undefined {
  if (!record(value) || !record(value.zone) || !text(value.zone.id) || !text(value.zone.name) || !record(value.slot) ||
    !timestamp(value.slot.start) || !timestamp(value.slot.end) || Date.parse(value.slot.start) >= Date.parse(value.slot.end) ||
    Date.parse(value.slot.start) % 1_800_000 !== 0 || Date.parse(value.slot.end) % 1_800_000 !== 0 ||
    !timestamp(value.feature_as_of) || Date.parse(value.feature_as_of) > Date.now() || !text(value.model_version) || !band(value.band) ||
    !ratio(value.coverage) || typeof value.available !== 'boolean' || typeof value.proxy_metric !== 'boolean' || !context(value.context) ||
    (value.probability != null && !ratio(value.probability)) ||
    (value.insufficient_reason != null && (typeof value.insufficient_reason !== 'string' ||
      !['PREDICTION_DISABLED', 'COVERAGE_INSUFFICIENT', 'MODEL_UNAVAILABLE', 'NOT_READY'].includes(value.insufficient_reason)))) return
  if (expected && (value.zone.id !== expected.zoneId || Date.parse(value.slot.start) !== Date.parse(expected.start) ||
    Date.parse(value.slot.end) - Date.parse(value.slot.start) !== expected.duration * 60_000)) return
  return value as Prediction
}

export function reliable(value: Prediction): boolean {
  return value.available && value.coverage >= 0.90 && value.insufficient_reason == null
}

export function rankPredictions(values: Prediction[]): Prediction[] {
  const numeric = values.filter((value) => reliable(value) && value.probability != null)
  const first = numeric[0]
  if (!first) return []
  const comparable = numeric.filter((value) => value.model_version === first.model_version &&
    Date.parse(value.feature_as_of) === Date.parse(first.feature_as_of) && Date.parse(value.slot.start) === Date.parse(first.slot.start) &&
    Date.parse(value.slot.end) === Date.parse(first.slot.end))
  return comparable.length < 2 ? [] : comparable.sort((a, b) => b.probability! - a.probability!)
}

export function readAlternatives(value: unknown, duration: number): components['schemas']['Alternative'][] {
  if (!record(value) || !Array.isArray(value.items)) return []
  return value.items.slice(0, 3).flatMap((item: unknown) => {
    const prediction = readPrediction(item)
    if (!prediction || !reliable(prediction) || !record(item) || !text(item.reason) || typeof item.walking_minutes !== 'number' ||
      !Number.isSafeInteger(item.walking_minutes) || item.walking_minutes < 0 || Date.parse(prediction.slot.start) < Date.now() ||
      Date.parse(prediction.slot.end) - Date.parse(prediction.slot.start) !== duration * 60_000) return []
    return [{ ...prediction, reason: item.reason, walking_minutes: item.walking_minutes }]
  })
}
