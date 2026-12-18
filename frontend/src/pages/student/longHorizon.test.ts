import { expect, test } from 'vitest'
import type { components } from '../../api/schema'
import { shiftDate } from '../time'
import { pointsForDate, readLongHorizonForecast } from './longHorizon'

type Forecast = components['schemas']['LongHorizonForecast']
const point: components['schemas']['LongHorizonPoint'] = { slot_start: '2025-06-07T10:00:00+08:00', hour: 10,
  p50: 0.42, p90: 0.72, find_seat_probability: 0.68, band: 'MEDIUM', baseline_p50: 0.4, baseline_p90: 0.6, baseline_capacity: 12 }
const forecast: Forecast = { zone: { id: 'zn_east', name: '东区' }, available: true, horizon_days: 7, granularity: 'hour',
  proxy_metric: true, baseline_source: 'KTH_FAKE', method: 'b3_ratio_transfer_kth_baseline', anchor_date: '2025-06-02',
  anchor_mean_demand: 3200, target_start: '2025-06-03', feature_as_of: '2025-06-02T23:59:59+08:00', coverage: 0.94,
  demand_model_version: 'b3-7d-v1', find_seat_model_version: 'd2-v1', model_version: 'b3-7d-v1',
  demand_ratios: Array.from({ length: 7 }, (_, index) => ({ target_date: shiftDate('2025-06-03', index), p50_ratio: 1.05, p90_ratio: 1.2 })),
  series: [point], data_notes: ['占用按小时计算。'] }

test('比例可大于一；D+5 按响应起点加四天，缺失小时不补零', () => {
  const result = readLongHorizonForecast(forecast, 'zn_east')
  expect(result?.available).toBe(true)
  if (!result?.available) throw new Error('有效预测未通过校验')
  const points = pointsForDate(result, shiftDate(result.target_start, 4))
  expect(points).toHaveLength(24)
  expect(points[10]).toEqual(point)
  expect(points[9]).toBeUndefined()
})

test('UTC 时刻按上海日历归日；当日边界不偏移八小时', () => {
  const midnight = { ...point, hour: 0, slot_start: '2025-06-02T16:00:00Z' }
  const last = { ...point, hour: 23, slot_start: '2025-06-09T15:00:00Z' }
  const result = readLongHorizonForecast({ ...forecast, series: [midnight, last] }, 'zn_east')
  if (!result?.available) throw new Error('有效预测未通过校验')
  expect(pointsForDate(result, '2025-06-03')[0]).toEqual(midnight)
  expect(pointsForDate(result, '2025-06-09')[23]).toEqual(last)
})

test('不可用响应只留下原因，删除后端残留数字', () => {
  expect(readLongHorizonForecast({ ...forecast, available: false, insufficient_reason: 'MODEL_UNAVAILABLE' }, 'zn_east'))
    .toEqual({ available: false, insufficient_reason: 'MODEL_UNAVAILABLE' })
})

test.each([
  ['区域不符', { zone: { id: 'zn_north', name: '北区' } }],
  ['天数不符', { horizon_days: 1 }], ['低覆盖', { coverage: 0.89 }], ['非代理口径', { proxy_metric: false }],
  ['非法日期', { target_start: '2025-02-30' }], ['起点与锚点不符', { target_start: '2025-06-04' }],
  ['未来特征', { feature_as_of: '2999-06-02T00:00:00Z' }], ['空版本', { find_seat_model_version: '' }],
  ['非有限分母', { anchor_mean_demand: Infinity }], ['缺少每日比例', { demand_ratios: [] }],
  ['负比例', { demand_ratios: forecast.demand_ratios.map((item) => ({ ...item, p50_ratio: -1 })) }],
  ['重复小时', { series: [point, { ...point, slot_start: '2025-06-07T02:00:00Z' }] }],
  ['超出窗口', { series: [{ ...point, slot_start: '2025-06-10T10:00:00+08:00' }] }],
  ['前一日', { series: [{ ...point, slot_start: '2025-06-02T10:00:00+08:00' }] }],
  ['小时不符', { series: [{ ...point, hour: 11 }] }],
  ['不对齐整点', { series: [{ ...point, slot_start: '2025-06-07T10:00:01+08:00' }] }],
  ['概率越界', { series: [{ ...point, find_seat_probability: 1.01 }] }],
  ['概率非有限', { series: [{ ...point, find_seat_probability: NaN }] }],
  ['分位倒置', { series: [{ ...point, p50: 0.9 }] }],
  ['占用越界', { series: [{ ...point, p90: 1.1 }] }],
  ['负容量', { series: [{ ...point, baseline_capacity: -1 }] }],
  ['无效分档', { series: [{ ...point, band: 'UNKNOWN' }] }],
  ['错误原因类型', { insufficient_reason: { toString: 'invalid' } }],
] as const)('拒绝%s', (_, changes) => {
  expect(readLongHorizonForecast({ ...forecast, ...changes }, 'zn_east')).toBeUndefined()
})
