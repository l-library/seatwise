import { cleanup, render, screen } from '@testing-library/react'
import { afterEach, expect, test } from 'vitest'
import type { components } from '../../api/schema'
import { PredictionCard } from './PredictionPanel'
import { rankPredictions, readAlternatives, readPrediction } from './prediction'

const start = new Date(Math.ceil((Date.now() + 3_600_000) / 1_800_000) * 1_800_000).toISOString()
const search = { zoneId: 'zn_east', start, duration: 60 }
const value: components['schemas']['Prediction'] = {
  zone: { id: 'zn_east', name: '东区' }, slot: { start, end: new Date(Date.parse(start) + 3_600_000).toISOString() },
  feature_as_of: new Date(Date.now() - 60_000).toISOString(), model_version: 'calibrated-v1', band: 'HIGH', coverage: 0.94,
  available: true, probability: 0.71, proxy_metric: true,
  context: { data_sources: ['区域聚合信号'], assumptions: '开放安排不变，不保证有座。' },
}
afterEach(cleanup)

test('主视图给出找座机会，来源进入数据说明且不显示假设或免责声明', () => {
  render(<PredictionCard value={readPrediction(value, search)} />)
  for (const label of ['71%', '估算找座机会：较多', '来源：区域聚合信号', '模型版本：calibrated-v1', '数据覆盖：94%']) expect(screen.getByText(label)).toBeTruthy()
  expect(screen.getByText('数据说明').closest('details')?.open).toBe(false)
  expect(screen.queryByText(/不保证|假设：|置信分档/)).toBeNull()
})

test.each(['zone', 'slot', 'feature_as_of', 'model_version', 'band', 'coverage', 'proxy_metric', 'context'] as const)('缺失 %s 不展示任何预测数字', (field) => {
  const missing: Record<string, unknown> = { ...value }
  delete missing[field]
  render(<PredictionCard value={readPrediction(missing, search)} />)
  expect(screen.getByText('暂无预测')).toBeTruthy()
  expect(screen.queryByText(/71%|94%|calibrated-v1/)).toBeNull()
})

test.each([
  { coverage: 1.1 }, { coverage: Number.NaN }, { probability: -0.1 }, { probability: Number.POSITIVE_INFINITY },
  { band: 'UNKNOWN' }, { zone: { id: 'other', name: '别区' } }, { zone: null }, { slot: null },
  { slot: { ...value.slot, end: value.slot.start } }, { slot: { ...value.slot, end: new Date(Date.parse(start) + 1_800_000).toISOString() } },
  { feature_as_of: '2026-02-30T00:00:00+08:00' }, { feature_as_of: new Date(Date.now() + 86_400_000).toISOString() },
  { context: { data_sources: [], assumptions: '未知' } }, { context: { data_sources: ['聚合'], assumptions: ' ' } },
  { available: 'true' }, { proxy_metric: 'true' }, { insufficient_reason: '__proto__' }, { insufficient_reason: 'UNKNOWN' },
  { insufficient_reason: { toString: null } },
])('畸形或串查询响应拒绝：%j', (patch) => {
  expect(readPrediction({ ...value, ...patch }, search)).toBeUndefined()
})

test.each([{ available: false }, { coverage: 0.8999 }, { insufficient_reason: 'MODEL_UNAVAILABLE' }, { insufficient_reason: 'PREDICTION_DISABLED' }])('闸门降级隐藏数字：%j', (patch) => {
  render(<PredictionCard value={readPrediction({ ...value, ...patch }, search)} />)
  expect(screen.getByText('insufficient_reason' in patch ? patch.insufficient_reason === 'MODEL_UNAVAILABLE' ? '预测暂不可用' : '预测已关闭' : '暂无预测')).toBeTruthy()
  expect(screen.queryByText(/71%|94%|calibrated-v1/)).toBeNull()
})

test('G2 失败只保留分档，零概率与零步行时间不被误判缺失', () => {
  const { rerender } = render(<PredictionCard value={readPrediction({ ...value, probability: null }, search)} />)
  expect(screen.getByText('估算找座机会：较多')).toBeTruthy()
  expect(screen.queryByText('71%')).toBeNull()
  rerender(<PredictionCard value={readPrediction({ ...value, probability: 0 }, search)} />)
  expect(screen.getByText('0%')).toBeTruthy()
  const candidate = { ...value, probability: 0, walking_minutes: 0, reason: '同楼层开放区域。' }
  expect(readAlternatives({ items: Array(5).fill(candidate) }, 60)).toHaveLength(3)
  expect(readAlternatives({ items: [candidate] }, 60)[0].walking_minutes).toBe(0)
  for (const patch of [{ walking_minutes: -1 }, { walking_minutes: 0.5 }, { reason: '' }, { coverage: 0.89 }, { available: false }]) {
    expect(readAlternatives({ items: [{ ...candidate, ...patch }] }, 60)).toEqual([])
  }
  expect(readAlternatives({ items: [candidate] }, 30)).toEqual([])
})

test('区域排序仅比较同时点同模型的可靠数字，分档、不同版本与不同数据时间不混排', () => {
  const north = { ...value, zone: { id: 'zn_north', name: '北区' }, probability: 0.78 }
  expect(rankPredictions([value, north]).map((item) => item.zone.id)).toEqual(['zn_north', 'zn_east'])
  expect(rankPredictions([{ ...value, probability: 0 }, north])[1].probability).toBe(0)
  for (const patch of [{ probability: null }, { available: false }, { coverage: 0.89 }, { model_version: 'different-version' },
    { feature_as_of: new Date(Date.parse(value.feature_as_of) - 900_000).toISOString() },
    { slot: { ...value.slot, start: new Date(Date.parse(start) + 1_800_000).toISOString() } }]) {
    expect(rankPredictions([value, { ...north, ...patch }])).toEqual([])
  }
})
