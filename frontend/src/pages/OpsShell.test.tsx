import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import type { components } from '../api/schema'
import { clearSession, writeSession } from '../auth/session'
import OpsShell from './OpsShell'

type Model = components['schemas']['ModelInfo']
afterEach(() => { cleanup(); clearSession(); vi.unstubAllEnvs(); vi.unstubAllGlobals() })
const initial: Model[] = [
  { model_version: 'daily-active', family: 'DAILY_DEMAND', status: 'ACTIVE', release_eligible: true, metrics: { relative_gain: 0.22 }, gates: { g1: 'PASS' } },
  { model_version: 'find-active', family: 'FIND_SEAT', status: 'ACTIVE', release_eligible: true, metrics: { coverage: 0.94, calibration_gap_pp: 3.1 }, gates: { g2: 'PASS', g3: 'PASS' } },
  { model_version: 'find-candidate', family: 'FIND_SEAT', status: 'CANDIDATE', release_eligible: true, metrics: { coverage: 0.95, calibration_gap_pp: 2.8 }, gates: { g2: 'PASS', g3: 'PASS' } },
  { model_version: 'find-failed', family: 'FIND_SEAT', status: 'CANDIDATE', metrics: { coverage: 0.94, calibration_gap_pp: 8.4 }, gates: { g2: 'FAIL', g3: 'PASS' } },
  { model_version: 'find-missing-gate', family: 'FIND_SEAT', status: 'CANDIDATE', metrics: {}, gates: { g2: 'PASS' } },
]
function session(role: 'OPERATOR' | 'ADMIN' | 'STUDENT' = 'OPERATOR') {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  writeSession({ access_token: 'operator-tests', role, expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: role, display_name: role, credit_score: 100 } })
}
function renderOps() { render(<MemoryRouter><OpsShell /></MemoryRouter>) }
async function openHistory() { fireEvent.click(await screen.findByText(/候选与历史版本/)) }
function confirmForm(reason = '核对校准后切换') {
  fireEvent.change(screen.getByRole('textbox', { name: '模型切换理由' }), { target: { value: reason } })
  fireEvent.click(screen.getByRole('checkbox', { name: '确认将此版本用于找座概率' }))
}

test.each(['STUDENT', 'ADMIN'] as const)('%s 无运维界面，且不会请求模型', (role) => {
  session(role)
  const fetcher = vi.fn()
  vi.stubGlobal('fetch', fetcher)
  renderOps()
  expect(screen.queryByRole('heading', { name: '模型运维' })).toBeNull()
  expect(fetcher).not.toHaveBeenCalled()
})

test('默认突出当前模型，历史折叠且只对可发布版本提供切换', async () => {
  session()
  vi.stubGlobal('fetch', async () => Response.json({ items: initial }))
  renderOps()
  const card = within((await screen.findByRole('heading', { name: 'find-active' })).closest('article')!)
  expect(card.getByText('3.1 个百分点')).toBeTruthy()
  expect(card.getByText('94%')).toBeTruthy()
  expect(card.queryByText('未提供')).toBeNull()
  expect(screen.getByText('22%')).toBeTruthy()
  expect(screen.getByText('find-candidate').closest('details')?.open).toBe(false)
  await openHistory()
  expect(screen.getByRole('button', { name: '切换到 find-candidate' })).toBeTruthy()
  expect(screen.queryByRole('button', { name: '切换到 find-failed' })).toBeNull()
  expect(screen.queryByRole('button', { name: '切换到 find-missing-gate' })).toBeNull()
})

test.each(['ACTIVE', 'CANDIDATE', 'ROLLED_BACK'] as const)('隐藏旧 7天需求比例区域及 %s 版本操作，仍展示新周模型', async (status) => {
  session()
  vi.stubGlobal('fetch', async () => Response.json({ items: [...initial,
    { model_version: 'b3-7d-legacy', family: 'DAILY_DEMAND_7D', status, previous_stable: true,
      release_eligible: true, metrics: {}, gates: { g1: 'PASS' } },
    { model_version: 'zone-7d-v2', family: 'ZONE_FORECAST_7D', status: 'ACTIVE',
      release_eligible: true, metrics: {}, gates: { g2: 'PASS', g3: 'PASS' } },
  ] }))
  renderOps()
  const weekly = within(await screen.findByRole('region', { name: '7天占用与找座模型' }))
  expect(weekly.getByRole('heading', { name: 'zone-7d-v2' })).toBeTruthy()
  expect(weekly.getByText('当前运行')).toBeTruthy()
  expect(screen.queryByRole('region', { name: '7天需求比例模型' })).toBeNull()
  expect(screen.queryByText('7天需求比例')).toBeNull()
  expect(screen.queryByText('b3-7d-legacy')).toBeNull()
  expect(screen.queryByRole('button', { name: /b3-7d-legacy/ })).toBeNull()
  expect(screen.getByRole('heading', { name: 'daily-active' })).toBeTruthy()
  expect(screen.queryByRole('alert')).toBeNull()
})

test('切换需要理由和确认；失败重试复用键、pending 去重、成功重读列表；回滚使用新键且不动其他族', async () => {
  session()
  const models = structuredClone(initial)
  const keys: string[] = []
  const bodies: string[] = []
  let fail!: (error: Error) => void
  const first = new Promise<Response>((_, reject) => { fail = reject })
  const fetcher = vi.fn(async (url: string, init: RequestInit = {}) => {
    if (init.method === 'POST') {
      keys.push(new Headers(init.headers).get('Idempotency-Key')!)
      bodies.push(String(init.body))
      if (keys.length === 1) return first
      const version = url.split('/')[5]
      const target = models.find((model) => model.model_version === version)!
      models.forEach((model) => { if (model.family === target.family && model.status === 'ACTIVE') { model.status = 'ROLLED_BACK'; model.previous_stable = true } })
      target.status = 'ACTIVE'; target.previous_stable = false
      return Response.json({ model_version: target.model_version, status: 'ACTIVE' })
    }
    return Response.json({ items: models })
  })
  vi.stubGlobal('fetch', fetcher)
  renderOps()
  await openHistory()
  fireEvent.click(await screen.findByRole('button', { name: '切换到 find-candidate' }))
  const form = screen.getByRole('textbox', { name: '模型切换理由' }).closest('form')!
  fireEvent.submit(form)
  expect(screen.getByRole('alert').textContent).toContain('请填写切换理由')
  expect(keys).toHaveLength(0)
  confirmForm()
  fireEvent.submit(form)
  fireEvent.submit(form)
  expect(keys).toHaveLength(1)
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '切换中…' }).closest('fieldset')?.disabled).toBe(true)
  await act(async () => { fail(new Error('断网')); await first.catch(() => {}) })
  await screen.findByRole('alert')
  fireEvent.click(screen.getByRole('button', { name: '确认切换模型' }))
  await screen.findByText(/找座概率已切换至 find-candidate/)
  await screen.findByRole('button', { name: '回滚到 find-active' })
  expect(keys[1]).toBe(keys[0])
  expect(bodies[1]).toBe(bodies[0])
  expect(JSON.parse(bodies[1])).toEqual({ reason: '核对校准后切换', confirm: true })
  expect(fetcher.mock.calls.filter(([, init]) => init?.method !== 'POST').length).toBeGreaterThanOrEqual(2)
  expect(models.find((model) => model.model_version === 'daily-active')?.status).toBe('ACTIVE')
  fireEvent.click(screen.getByRole('button', { name: '回滚到 find-active' }))
  confirmForm('回滚确认')
  fireEvent.click(screen.getByRole('button', { name: '确认切换模型' }))
  await screen.findByText(/找座概率已切换至 find-active/)
  expect(keys[2]).not.toBe(keys[0])
  expect(models.find((model) => model.model_version === 'find-active')?.status).toBe('ACTIVE')
})

test('加载错误能重试，畸形列表不挂载切换按钮，未知或非数值指标不冒充零', async () => {
  session()
  let response: unknown = { items: [{ model_version: 'broken', family: 'FIND_SEAT', status: 'CANDIDATE' }] }
  vi.stubGlobal('fetch', async () => Response.json(response))
  renderOps()
  await screen.findByRole('alert')
  expect(screen.queryByRole('button', { name: /切换到/ })).toBeNull()
  response = { items: [{ ...initial[2], metrics: { coverage: '0.95', calibration_gap_pp: -1 } }] }
  fireEvent.click(screen.getByRole('button', { name: '重试' }))
  await openHistory()
  await screen.findByRole('heading', { name: 'find-candidate' })
  expect(screen.getAllByText('格式无效')).toHaveLength(2)
})

test.each([403, 409, 500])('切换 HTTP %s 保留确认与输入，不显示成功', async (status) => {
  session()
  vi.stubGlobal('fetch', async (_: string, init: RequestInit = {}) => init.method === 'POST'
    ? Response.json({ type: 'about:blank', title: '切换失败', code: 'INTERNAL', detail: '服务端拒绝本次切换。', trace_id: 'model-error' }, { status })
    : Response.json({ items: initial }))
  renderOps()
  await openHistory()
  fireEvent.click(await screen.findByRole('button', { name: '切换到 find-candidate' }))
  confirmForm()
  fireEvent.click(screen.getByRole('button', { name: '确认切换模型' }))
  await screen.findByRole('alert')
  expect(screen.getByRole<HTMLInputElement>('textbox', { name: '模型切换理由' }).value).toBe('核对校准后切换')
  expect(screen.getByRole<HTMLInputElement>('checkbox').checked).toBe(true)
  expect(screen.queryByText(/已切换至/)).toBeNull()
  await waitFor(() => expect(screen.getByRole<HTMLButtonElement>('button', { name: '确认切换模型' }).disabled).toBe(false))
})

test('同一模型族多个生效版本拒绝展示可切换列表', async () => {
  session()
  vi.stubGlobal('fetch', async () => Response.json({ items: initial.map((model) => model.model_version === 'find-candidate' ? { ...model, status: 'ACTIVE' } : model) }))
  renderOps()
  expect((await screen.findByRole('alert')).textContent).toContain('同类模型存在多个运行版本')
  expect(screen.queryByRole('button', { name: /切换到/ })).toBeNull()
})

test('失败后修改理由是新操作，必须使用新幂等键', async () => {
  session()
  const keys: string[] = []
  vi.stubGlobal('fetch', async (_: string, init: RequestInit = {}) => {
    if (init.method === 'POST') {
      keys.push(new Headers(init.headers).get('Idempotency-Key')!)
      throw new Error('断网')
    }
    return Response.json({ items: initial })
  })
  renderOps()
  await openHistory()
  fireEvent.click(await screen.findByRole('button', { name: '切换到 find-candidate' }))
  confirmForm()
  fireEvent.click(screen.getByRole('button', { name: '确认切换模型' }))
  await screen.findByRole('alert')
  fireEvent.change(screen.getByRole('textbox', { name: '模型切换理由' }), { target: { value: '修正后的切换理由' } })
  fireEvent.click(screen.getByRole('button', { name: '确认切换模型' }))
  await screen.findByRole('alert')
  expect(keys).toHaveLength(2)
  expect(keys[1]).not.toBe(keys[0])
})
