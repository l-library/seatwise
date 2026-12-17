import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { createMemoryRouter, MemoryRouter, RouterProvider } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import { routes } from '../../app/router'
import { clearSession, writeSession } from '../../auth/session'
import SimulationPage from './SimulationPage'

const policy = { policy_version: 12, params: { grace_period_minutes: 30 }, public_params: {}, effective_at: '2026-11-01T00:00:00Z' }
const accepted = { simulation_id: 'sim-30-60', status: 'QUEUED', poll_after_seconds: 1 }
const report = {
  simulation_id: accepted.simulation_id, status: 'DONE', baseline: { policy_version: 12, params: { grace_period_minutes: 30 } },
  candidate: { params: { grace_period_minutes: 60 } }, window: { from: '2026-11-01', to: '2026-11-29' },
  direction_only: false, coverage: 0.95, model_version: 'd2-release', data_notes: ['爽约率与停留时长来自假设，不是实测。'],
  results: [
    { key: 'effective_utilization', baseline: 0.6, candidate: 0.65, delta: 0.05, unit: 'ratio', confidence: 'MEDIUM' },
    { key: 'waste_seat_minutes', baseline: 1200, candidate: 1100, delta: -100, unit: 'seat_minutes', confidence: 'MEDIUM' },
    { key: 'find_seat_failure_rate', baseline: 0.2, candidate: 0.18, delta: -0.02, unit: 'ratio', confidence: 'HIGH' },
    { key: 'reject_rate', baseline: 0.1, candidate: 0.1, delta: 0, unit: 'ratio' },
  ],
}
afterEach(() => { cleanup(); clearSession(); vi.unstubAllGlobals(); vi.unstubAllEnvs(); vi.useRealTimers() })
function session(role: 'ADMIN' | 'OPERATOR' | 'STUDENT' = 'ADMIN') {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  writeSession({ role, access_token: 'simulation-tests', expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: role, display_name: role, credit_score: 100 } })
}
function setup(result: unknown = report, currentPolicy = policy) {
  session()
  const fetcher = vi.fn(async (url: string, init: RequestInit = {}) => {
    if (url.endsWith('/admin/simulations/window')) return Response.json({ from: '2026-11-01', to: '2026-11-29' })
    if (url.endsWith('/policies/current')) return Response.json(currentPolicy)
    if (url.endsWith('/admin/simulations')) return Response.json(accepted, { status: 202 })
    if (url.endsWith('/policies') && init?.method === 'POST') return Response.json({ ...policy, policy_version: 13 }, { status: 201 })
    return Response.json(result)
  })
  vi.stubGlobal('fetch', fetcher)
  render(<MemoryRouter><SimulationPage /></MemoryRouter>)
  return fetcher
}
async function start() {
  await screen.findByRole('button', { name: '发起模拟' })
  fireEvent.change(screen.getByLabelText('开始日期'), { target: { value: '2026-11-01' } })
  fireEvent.change(screen.getByLabelText('结束日期'), { target: { value: '2026-11-28' } })
  fireEvent.click(screen.getByRole('button', { name: '发起模拟' }))
}
function save() {
  fireEvent.change(screen.getByLabelText('新版本变更理由'), { target: { value: '比较 30 与 60 分钟后保存待审核' } })
  fireEvent.click(screen.getByRole('button', { name: '保存为政策草稿' }))
}
test('默认提交 30→60 并展示四项指标；只保存为新草稿，不调用生效接口', async () => {
  const fetcher = setup()
  await screen.findByRole('button', { name: '发起模拟' })
  const candidate = screen.getByLabelText<HTMLInputElement>('候选签到宽限期（分钟）')
  expect(candidate.value).toBe('60')
  expect(candidate.max).toBe('60')
  expect(candidate.checkValidity()).toBe(true)
  await start()
  await screen.findByRole('table')
  expect(screen.getByText('签到宽限期 30 分钟与 60 分钟对比')).toBeTruthy()
  expect(screen.getByText('增加 5 个百分点')).toBeTruthy()
  expect(screen.getByText('减少 100 座·分钟')).toBeTruthy()
  expect(screen.getAllByText('中', { selector: 'td' })).toHaveLength(2)
  expect(screen.getByText('未提供（仅方向）', { selector: 'td' })).toBeTruthy()
  expect(screen.queryByText('爽约率与停留时长来自假设，不是实测。')).toBeNull()
  save()
  await screen.findByText(/版本 13 已保存为草稿，未生效/)
  expect(document.activeElement?.textContent).toContain('版本 13 已保存为草稿，未生效')
  const posts = fetcher.mock.calls.filter(([, init]) => init?.method === 'POST')
  expect(posts).toHaveLength(2)
  expect(JSON.parse(String(posts[0][1]?.body))).toEqual({ baseline: 'current', candidate_params: { grace_period_minutes: 60 }, window: { from: '2026-11-01', to: '2026-11-29' } })
  expect(JSON.parse(String(posts[1][1]?.body))).toEqual({ params: { grace_period_minutes: 60 }, reason: '比较 30 与 60 分钟后保存待审核' })
  expect(new Headers(posts[1][1]?.headers).get('Idempotency-Key')).toBeTruthy()
  expect(fetcher.mock.calls.some(([url]) => url.includes('activate'))).toBe(false)
})
test('方向性报告不泄露指标数值或置信等级，不使用颜色区分增减', async () => {
  setup({ ...report, direction_only: true })
  await start()
  const table = within(await screen.findByRole('table'))
  expect(table.queryByText('60%')).toBeNull()
  expect(table.queryByText('1200 座·分钟')).toBeNull()
  expect(table.queryByText('中')).toBeNull()
  expect(table.getAllByText('趋势对比')).toHaveLength(8)
  expect(table.getByText('增加')).toBeTruthy()
  expect(table.getAllByText('减少')).toHaveLength(2)
})
test('低置信或缺失置信的指标即使未标 direction_only 也只给方向', async () => {
  setup({ ...report, results: report.results.map((row) => row.key === 'waste_seat_minutes' ? { ...row, confidence: 'LOW' } : row) })
  await start()
  const table = within(await screen.findByRole('table'))
  expect(table.getByText('低（仅方向）')).toBeTruthy()
  expect(table.getByText('未提供（仅方向）')).toBeTruthy()
  expect(table.queryByText('1200 座·分钟')).toBeNull()
  expect(table.getAllByText('趋势对比')).toHaveLength(4)
  expect(table.getByText('60%')).toBeTruthy()
})
test.each([
  { ...report, simulation_id: 'other' }, { ...report, direction_only: undefined },
  { ...report, results: report.results.slice(1) }, { ...report, results: [...report.results.slice(0, 3), report.results[0]] },
  { ...report, results: report.results.map((row) => ({ ...row, delta: 99 })) },
  { ...report, candidate: { params: { grace_period_minutes: 25 } } },
  { ...report, coverage: 1.2 }, { ...report, data_notes: [42] }, { ...report, model_version: { id: 'invalid' } },
])('畸形或串任务结果不能展示数值或保存：%j', async (result) => {
  setup(result)
  await start()
  await screen.findByRole('alert')
  expect(screen.queryByRole('table')).toBeNull()
  expect(screen.queryByRole('button', { name: '保存为政策草稿' })).toBeNull()
})
test('基线已切换时禁止把局部参数继承到另一版本', async () => {
  const fetcher = setup()
  await start()
  await screen.findByRole('table')
  fetcher.mockImplementation(async () => Response.json({ ...policy, policy_version: 14 }))
  save()
  await screen.findByRole('alert')
  expect(fetcher.mock.calls.filter(([url, init]) => url.endsWith('/policies') && init?.method === 'POST')).toHaveLength(0)
})
test('保存失败保留输入及幂等键；编辑理由换键，不自动激活', async () => {
  const fetcher = setup()
  await start()
  await screen.findByRole('table')
  fetcher.mockImplementation(async (url) => {
    if (url.endsWith('/policies/current')) return Response.json(policy)
    throw new Error('断网')
  })
  save()
  await screen.findByRole('alert')
  fireEvent.click(screen.getByRole('button', { name: '保存为政策草稿' }))
  await waitFor(() => expect(fetcher.mock.calls.filter(([url]) => url.endsWith('/policies'))).toHaveLength(2))
  await waitFor(() => expect(screen.getByRole<HTMLButtonElement>('button', { name: '保存为政策草稿' }).closest('fieldset')?.disabled).toBe(false))
  const keys = () => fetcher.mock.calls.filter(([url]) => url.endsWith('/policies')).map(([, init]) => new Headers(init?.headers).get('Idempotency-Key'))
  expect(keys()[0]).toBe(keys()[1])
  fireEvent.change(screen.getByLabelText('新版本变更理由'), { target: { value: '新的理由' } })
  fireEvent.click(screen.getByRole('button', { name: '保存为政策草稿' }))
  await waitFor(() => expect(keys()).toHaveLength(3))
  expect(keys()[2]).not.toBe(keys()[0])
})
test('串行轮询运行状态，停止查看会中止迟到请求且不取消服务端任务', async () => {
  const fetcher = setup({ ...report, status: 'RUNNING', results: [] })
  await start()
  await screen.findByText('任务运行中')
  let resolve!: (value: Response) => void
  let signal: AbortSignal | null | undefined
  fetcher.mockImplementation(async (url, init) => {
    if (url.endsWith('/admin/simulations/sim-30-60')) {
      signal = init?.signal
      return new Promise<Response>((done) => { resolve = done })
    }
    return Response.json(policy)
  })
  await waitFor(() => expect(signal).toBeTruthy(), { timeout: 2500 })
  fireEvent.click(screen.getByRole('button', { name: '返回参数' }))
  expect(signal?.aborted).toBe(true)
  await act(async () => { resolve(Response.json(report)) })
  await screen.findByRole('button', { name: '发起模拟' })
  expect(screen.queryByRole('table')).toBeNull()
  expect(fetcher.mock.calls.filter(([, init]) => init?.method === 'DELETE')).toHaveLength(0)
})
test.each([409, 503])('发起模拟 HTTP %s 显示错误，不生成夹具报告', async (status) => {
  const fetcher = setup()
  fetcher.mockImplementation(async (url) => url.endsWith('/policies/current') ? Response.json(policy) : url.endsWith('/admin/simulations/window') ? Response.json({ from: '2026-11-01', to: '2026-11-29' }) : Response.json({ type: 'about:blank', title: '模拟不可用', detail: '模拟尚未接通或已有任务。', code: 'SIMULATION_RUNNING', trace_id: 'sim-failure' }, { status }))
  await start()
  await screen.findByRole('alert')
  expect(screen.queryByRole('table')).toBeNull()
  expect(screen.getByLabelText<HTMLInputElement>('开始日期').value).toBe('2026-11-01')
})
test.each(['STUDENT', 'OPERATOR'] as const)('%s 不能进入管理模拟页且不请求模拟', async (role) => {
  session(role)
  const fetcher = vi.fn()
  vi.stubGlobal('fetch', fetcher)
  render(<RouterProvider router={createMemoryRouter(routes, { initialEntries: ['/admin/simulations'] })} />)
  await screen.findByRole('heading', { name: '无权访问该页面' })
  expect(screen.queryByRole('heading', { name: '政策效果模拟' })).toBeNull()
  expect(fetcher).not.toHaveBeenCalled()
})

test('轮询读取失败后只重试读取，完成后停止，不重复发起任务', async () => {
  const fetcher = setup({ ...report, status: 'QUEUED', results: [] })
  await start()
  await screen.findByText('任务排队中')
  fetcher.mockImplementation(async () => { throw new Error('读取断网') })
  await screen.findByRole('alert', {}, { timeout: 2500 })
  fetcher.mockImplementation(async () => Response.json(report))
  fireEvent.click(screen.getByRole('button', { name: '重试' }))
  await screen.findByRole('table')
  expect(fetcher.mock.calls.filter(([, init]) => init?.method === 'POST')).toHaveLength(1)
})
test('FAILED 任务无保存入口', async () => {
  setup({ ...report, status: 'FAILED', results: [] })
  await start()
  await screen.findByRole('alert')
  expect(screen.queryByRole('button', { name: '保存为政策草稿' })).toBeNull()
})
test('日期反向、未来区间及与基线相同的候选不会发送模拟', async () => {
  const fetcher = setup()
  await screen.findByRole('button', { name: '发起模拟' })
  const from = screen.getByLabelText('开始日期')
  const to = screen.getByLabelText('结束日期')
  const form = from.closest('form')!
  fireEvent.change(from, { target: { value: '2026-11-28' } })
  fireEvent.change(to, { target: { value: '2026-11-01' } })
  fireEvent.submit(form)
  expect(screen.getByRole('alert')).toBeTruthy()
  fireEvent.change(from, { target: { value: '2099-11-01' } })
  fireEvent.change(to, { target: { value: '2099-11-29' } })
  fireEvent.submit(form)
  expect(screen.getByRole('alert')).toBeTruthy()
  fireEvent.change(from, { target: { value: '2026-11-01' } })
  fireEvent.change(to, { target: { value: '2026-11-28' } })
  fireEvent.change(screen.getByLabelText('候选签到宽限期（分钟）'), { target: { value: '30' } })
  fireEvent.submit(form)
  expect(screen.getByRole('alert').textContent).toContain('与当前不同')
  expect(fetcher.mock.calls.filter(([, init]) => init?.method === 'POST')).toHaveLength(0)
})

test.each([4, 61, 45.9, 45])('非法或不支持的候选 %s 不发送模拟', async (grace) => {
  const fetcher = setup()
  await screen.findByRole('button', { name: '发起模拟' })
  fireEvent.change(screen.getByLabelText('开始日期'), { target: { value: '2026-11-01' } })
  fireEvent.change(screen.getByLabelText('结束日期'), { target: { value: '2026-11-28' } })
  const candidate = screen.getByLabelText('候选签到宽限期（分钟）')
  fireEvent.change(candidate, { target: { value: String(grace) } })
  fireEvent.submit(candidate.closest('form')!)
  expect(screen.getByRole('alert')).toBeTruthy()
  expect(fetcher.mock.calls.filter(([, init]) => init?.method === 'POST')).toHaveLength(0)
})

test('60 分钟生效政策可读取，但不支持的基线不发送模拟', async () => {
  const fetcher = setup(report, { ...policy, params: { grace_period_minutes: 60 } })
  await screen.findByText('当前签到宽限期：60 分钟')
  fireEvent.change(screen.getByLabelText('开始日期'), { target: { value: '2026-11-01' } })
  fireEvent.change(screen.getByLabelText('结束日期'), { target: { value: '2026-11-28' } })
  const candidate = screen.getByLabelText('候选签到宽限期（分钟）')
  fireEvent.change(candidate, { target: { value: '30' } })
  fireEvent.submit(candidate.closest('form')!)
  expect(screen.getByRole('alert').textContent).toContain('当前模拟仅支持当前 30 分钟与候选 60 分钟的对比')
  expect(fetcher.mock.calls.filter(([, init]) => init?.method === 'POST')).toHaveLength(0)
})
