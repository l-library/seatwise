import { afterEach, beforeEach, expect, test, vi } from 'vitest'
import { apiGet, apiPost } from './client'
import { newIdempotencyKey } from './idempotency'
import { mockFetch } from './weekTwoMock'

beforeEach(() => { vi.stubEnv('DEV', true); vi.stubEnv('VITE_SEATWISE_MOCK', 'true') })
afterEach(() => { vi.unstubAllEnvs(); vi.useRealTimers() })
async function token(username: string) { return (await apiPost('/auth/login', { username, password: 'demo' }, {})).access_token }

test('预测口径、三条上限和角色隔离由 mock 独立执行', async () => {
  const student = await token('student')
  const operator = await token('operator')
  const admin = await token('admin')
  const options = { token: student, pathParams: { zone_id: 'zn_east' }, query: { slot_start: '2042-03-18T10:00:00+08:00', duration_minutes: '60' } }
  const value = await apiGet('/zones/{zone_id}/find-seat-probability', options)
  expect(value).toMatchObject({ available: true, probability: 0.56, coverage: 0.94, proxy_metric: true, model_version: 'demo-find-v1', context: { data_sources: expect.any(Array) } })
  expect(value.slot).toEqual({ start: '2042-03-18T10:00:00.000+08:00', end: '2042-03-18T11:00:00.000+08:00' })
  const list = await apiGet('/zones/{zone_id}/alternatives', { ...options, query: { ...options.query, limit: '3' } })
  expect(list.items.length).toBeLessThanOrEqual(3)
  expect(list.items[0]).toMatchObject({ zone: { id: 'zn_north' }, walking_minutes: 6, reason: expect.any(String) })
  await expect(apiGet('/zones/{zone_id}/alternatives', { ...options, query: { ...options.query, limit: '4' } })).rejects.toMatchObject({ status: 400 })
  const closed = await apiGet('/zones/{zone_id}/find-seat-probability', { ...options, query: { ...options.query, slot_start: '2042-03-18T23:00:00+08:00' } })
  expect(closed).toMatchObject({ available: false, probability: null, insufficient_reason: 'NOT_READY' })
  await expect(apiGet('/admin/models', { token: student })).rejects.toMatchObject({ status: 403 })
  await expect(apiGet('/zones/{zone_id}/find-seat-probability', { ...options, token: operator })).rejects.toMatchObject({ status: 403 })
  await expect(apiGet('/zones', { token: operator })).rejects.toMatchObject({ status: 403 })
  expect((await apiGet('/admin/models', { token: admin })).items).toHaveLength(6)
})

test('模型切换只动本族；拒绝越权/缺确认/失败闸门/非法键；重试绑定 actor、目标和归一化意图并重放首次快照', async () => {
  const operator = await token('operator')
  const admin = await token('admin')
  const student = await token('student')
  const key = newIdempotencyKey()
  const path = '/api/v1/admin/models/demo-find-v2/activate'
  const request = (actor: string, payload: object, idempotency = key, url = path) => mockFetch(url, {
    method: 'POST', headers: { Authorization: `Bearer ${actor}`, 'Idempotency-Key': idempotency }, body: JSON.stringify(payload),
  })
  const body = { reason: '核对校准后切换', confirm: true }
  expect((await request(admin, body)).status).toBe(403)
  expect((await request(student, body)).status).toBe(403)
  expect((await request(operator, body, '')).status).toBe(400)
  expect((await request(operator, body, 'bad-key')).status).toBe(400)
  expect((await request(operator, { ...body, confirm: false })).status).toBe(400)
  expect((await request(operator, { ...body, reason: ' ' })).status).toBe(400)
  expect((await request(operator, body, key, '/api/v1/admin/models/demo-find-uncalibrated/activate')).status).toBe(400)
  const first = await request(operator, body)
  expect(first.status).toBe(200)
  const replay = await request(operator, { ...body, reason: ` ${body.reason} ` })
  expect(replay.headers.get('Idempotent-Replay')).toBe('true')
  expect(await replay.json()).toEqual(await first.json())
  expect((await request(operator, { ...body, reason: '不同意图' })).status).toBe(400)
  expect((await request(operator, body, key, '/api/v1/admin/models/demo-find-v1/activate')).status).toBe(400)
  const versions = (await apiGet('/admin/models', { token: operator })).items
  expect(versions.find((model) => model.model_version === 'demo-find-v2')?.status).toBe('ACTIVE')
  expect(versions.find((model) => model.model_version === 'demo-find-v1')?.status).toBe('ROLLED_BACK')
  expect(versions.find((model) => model.family === 'DAILY_DEMAND')?.status).toBe('ACTIVE')
  expect(versions.find((model) => model.family === 'OCCUPANCY')?.status).toBe('ACTIVE')
  await apiPost('/admin/models/{model_version}/activate', { ...body, confirm: true }, { token: operator, idempotencyKey: newIdempotencyKey(), pathParams: { model_version: 'demo-find-v1' } })
  expect(await (await request(operator, body)).json()).toEqual({ model_version: 'demo-find-v2', status: 'ACTIVE' })
  expect((await apiGet('/admin/models', { token: operator })).items.find((model) => model.family === 'FIND_SEAT' && model.status === 'ACTIVE')?.model_version).toBe('demo-find-v1')
})


test('长期 mock 随历史时钟滚动，覆盖完整七天和上海日期边界，支持不可用及参数/权限校验', async () => {
  vi.setSystemTime(new Date('2031-03-18T09:50:00+08:00'))
  const student = await token('student')
  const options = { token: student, pathParams: { zone_id: 'zn_east' }, query: { days: '7', granularity: 'hour' } }
  const value = await apiGet('/zones/{zone_id}/long-horizon-forecast', options)
  expect(value).toMatchObject({ available: true, horizon_days: 7, anchor_date: '2031-03-17', target_start: '2031-03-18',
    demand_model_version: 'demo-demand-7d-v1', find_seat_model_version: 'demo-find-v1', proxy_metric: true })
  expect(value.demand_ratios).toHaveLength(7)
  expect(value.series).toHaveLength(168)
  expect(value.series[0].slot_start).toBe('2031-03-18T00:00:00+08:00')
  expect(value.series[167].slot_start).toBe('2031-03-24T23:00:00+08:00')
  const oneDay = await apiGet('/zones/{zone_id}/long-horizon-forecast', { ...options, query: { days: '1', from: '2031-03-18' } })
  expect(oneDay.series).toHaveLength(24)
  vi.setSystemTime(new Date('2031-03-19T00:05:00+08:00'))
  options.token = await token('student')
  const next = await apiGet('/zones/{zone_id}/long-horizon-forecast', options)
  expect(next).toMatchObject({ anchor_date: '2031-03-18', target_start: '2031-03-19' })
  const absent = await apiGet('/zones/{zone_id}/long-horizon-forecast', { ...options, query: { from: '2042-03-18' } })
  expect(absent).toMatchObject({ available: false, insufficient_reason: 'NOT_READY', demand_ratios: [], series: [] })
  const invalidQueries: Record<string, string>[] = [{ days: '8' }, { days: '1.5' }, { granularity: 'day' }, { from: '2025-02-30' }]
  for (const query of invalidQueries) {
    await expect(apiGet('/zones/{zone_id}/long-horizon-forecast', { ...options, query })).rejects.toMatchObject({ status: 400 })
  }
  await expect(apiGet('/zones/{zone_id}/long-horizon-forecast', { ...options, pathParams: { zone_id: 'absent' } })).rejects.toMatchObject({ status: 404 })
  await expect(apiGet('/zones/{zone_id}/long-horizon-forecast', { ...options, token: await token('admin') })).rejects.toMatchObject({ status: 403 })
  await expect(apiGet('/zones/{zone_id}/long-horizon-forecast', { ...options, token: await token('operator') })).rejects.toMatchObject({ status: 403 })
})

test('七天需求模型激活只需 g1，且不更改短期模型', async () => {
  const operator = await token('operator')
  await apiPost('/admin/models/{model_version}/activate', { reason: '核对七天需求闸门', confirm: true }, {
    token: operator, idempotencyKey: newIdempotencyKey(), pathParams: { model_version: 'demo-demand-7d-v1' },
  })
  const models = (await apiGet('/admin/models', { token: operator })).items
  expect(models.find((model) => model.family === 'DAILY_DEMAND_7D')).toMatchObject({ status: 'ACTIVE', gates: { g1: 'PASS' } })
  for (const family of ['DAILY_DEMAND', 'OCCUPANCY', 'FIND_SEAT']) expect(models.find((model) => model.family === family && model.status === 'ACTIVE')).toBeTruthy()
})
