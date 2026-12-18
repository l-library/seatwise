import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { createMemoryRouter, MemoryRouter, RouterProvider } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import { routes } from '../../app/router'
import { clearSession, writeSession } from '../../auth/session'
import SimulationPage from './SimulationPage'

const baseParams = {
  grace_period_minutes: 30,
  away_timeout_minutes: 30,
  max_booking_minutes: { single: 240, daily: 480 },
}
type PolicyFixture = { policy_version: number; params: Record<string, unknown>; public_params?: Record<string, unknown>; effective_at?: string }
const policy: PolicyFixture = { policy_version: 12, params: baseParams, public_params: {}, effective_at: '2026-11-01T00:00:00Z' }
const accepted = { simulation_id: 'sim-replay', status: 'QUEUED', poll_after_seconds: 1 }
const defaultCandidate = { grace_period_minutes: 10 }

function makeReport(
  candidate: Record<string, unknown> = defaultCandidate,
  overrides: Record<string, unknown> = {},
  currentPolicy: PolicyFixture = policy,
) {
  return {
    simulation_id: accepted.simulation_id,
    status: 'DONE',
    baseline: { policy_version: currentPolicy.policy_version, params: currentPolicy.params },
    candidate: { params: candidate },
    window: { from: '2026-11-01', to: '2026-11-29' },
    direction_only: false,
    coverage: 1,
    model_version: 'booking-replay-v1',
    data_notes: ['窗口内读取预约与状态事件并按日重放。'],
    results: [
      { key: 'effective_utilization', baseline: 0.6, candidate: 0.55, delta: -0.05, unit: 'ratio' },
      { key: 'waste_seat_minutes', baseline: 1200, candidate: 1300, delta: 100, unit: 'seat_minutes' },
      { key: 'missed_check_in_rate', baseline: 0.05, candidate: 0.2, delta: 0.15, unit: 'ratio' },
      { key: 'rejected_booking_rate', baseline: 0, candidate: 0, delta: 0, unit: 'ratio' },
    ],
    ...overrides,
  }
}

afterEach(() => { cleanup(); clearSession(); vi.unstubAllGlobals(); vi.unstubAllEnvs(); vi.useRealTimers() })

function session(role: 'ADMIN' | 'OPERATOR' | 'STUDENT' = 'ADMIN') {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  writeSession({ role, access_token: 'simulation-tests', expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: role, display_name: role, credit_score: 100 } })
}

function setup(
  result: unknown = makeReport(),
  currentPolicy: PolicyFixture = policy,
  history = { from: '2026-11-01', to: '2026-11-29' },
) {
  session()
  const fetcher = vi.fn(async (url: string, init: RequestInit = {}) => {
    if (url.endsWith('/admin/simulations/window')) return Response.json(history)
    if (url.endsWith('/policies/current')) return Response.json(currentPolicy)
    if (url.endsWith('/admin/simulations')) return Response.json(accepted, { status: 202 })
    if (url.endsWith('/policies') && init?.method === 'POST') return Response.json({ ...currentPolicy, policy_version: currentPolicy.policy_version + 1 }, { status: 201 })
    return Response.json(result)
  })
  vi.stubGlobal('fetch', fetcher)
  render(<MemoryRouter><SimulationPage /></MemoryRouter>)
  return fetcher
}

async function selectDates() {
  await screen.findByRole('button', { name: '发起模拟' })
  fireEvent.change(screen.getByLabelText('开始日期'), { target: { value: '2026-11-01' } })
  fireEvent.change(screen.getByLabelText('结束日期'), { target: { value: '2026-11-28' } })
}

async function start(grace = 10) {
  await selectDates()
  fireEvent.change(screen.getByLabelText('候选签到宽限期（分钟）'), { target: { value: String(grace) } })
  fireEvent.click(screen.getByRole('button', { name: '发起模拟' }))
}

function save(reason = '比较不同政策参数的模拟结果') {
  fireEvent.change(screen.getByLabelText('新版本变更理由'), { target: { value: reason } })
  fireEvent.click(screen.getByRole('button', { name: '保存为政策草稿' }))
}

test('可调整四项候选参数并展示真实引用指标；只保存为新草稿，不调用生效接口', async () => {
  const candidate = { grace_period_minutes: 10, away_timeout_minutes: 20, max_booking_minutes: { single: 90, daily: 300 } }
  const fetcher = setup(makeReport(candidate))
  await screen.findByRole('button', { name: '发起模拟' })
  expect(screen.getByText('按所选日期重放已记录的历史预约与使用事件。')).toBeTruthy()
  expect(screen.queryByText(/KTH|合成假设|方向性报告|不代表真实/)).toBeNull()
  const fields = [
    ['候选签到宽限期（分钟）', '30', '60'],
    ['候选暂离超时（分钟）', '30', '60'],
    ['候选单次预约上限（分钟）', '240', '240'],
    ['候选单日预约上限（分钟）', '480', '720'],
  ] as const
  for (const [label, value, max] of fields) {
    const input = screen.getByLabelText<HTMLInputElement>(label)
    expect(input.value).toBe(value)
    expect(input.max).toBe(max)
    expect(input.checkValidity()).toBe(true)
  }
  await selectDates()
  fireEvent.change(screen.getByLabelText('候选签到宽限期（分钟）'), { target: { value: '10' } })
  fireEvent.change(screen.getByLabelText('候选暂离超时（分钟）'), { target: { value: '20' } })
  fireEvent.change(screen.getByLabelText('候选单次预约上限（分钟）'), { target: { value: '90' } })
  fireEvent.change(screen.getByLabelText('候选单日预约上限（分钟）'), { target: { value: '300' } })
  fireEvent.click(screen.getByRole('button', { name: '发起模拟' }))
  await screen.findByRole('table')
  expect(screen.getByText('政策对比：签到宽限期 30 → 10 分钟；暂离超时 30 → 20 分钟；单次预约上限 240 → 90 分钟；单日预约上限 480 → 300 分钟')).toBeTruthy()
  const table = within(screen.getByRole('table'))
  expect(table.getByText('有效利用率')).toBeTruthy()
  expect(table.getByText('60%')).toBeTruthy()
  expect(table.getByText('55%')).toBeTruthy()
  expect(table.getByText('-5 个百分点')).toBeTruthy()
  expect(table.getByText('未使用座位分钟')).toBeTruthy()
  expect(table.getByText('1200 座·分钟')).toBeTruthy()
  expect(table.getByText('1300 座·分钟')).toBeTruthy()
  expect(table.getByText('+100 座·分钟')).toBeTruthy()
  expect(table.getByText('未按时签到率')).toBeTruthy()
  expect(table.getByText('5%')).toBeTruthy()
  expect(table.getByText('20%')).toBeTruthy()
  expect(table.getByText('+15 个百分点')).toBeTruthy()
  expect(table.getByText('规则拒绝预约率')).toBeTruthy()
  expect(table.getAllByText('0%')).toHaveLength(2)
  expect(table.getByText('无变化')).toBeTruthy()
  expect(table.queryByText(/仅方向|趋势对比|低（/)).toBeNull()
  save('收紧宽限期与时长上限后保存审核')
  await screen.findByText(/版本 13 已保存为草稿，未生效/)
  expect(document.activeElement?.textContent).toContain('版本 13 已保存为草稿，未生效')
  const posts = fetcher.mock.calls.filter(([, init]) => init?.method === 'POST')
  expect(posts).toHaveLength(2)
  expect(JSON.parse(String(posts[0][1]?.body))).toEqual({
    baseline: 'current', candidate_params: candidate, window: { from: '2026-11-01', to: '2026-11-29' },
  })
  expect(JSON.parse(String(posts[1][1]?.body))).toEqual({ params: candidate, reason: '收紧宽限期与时长上限后保存审核' })
  expect(new Headers(posts[1][1]?.headers).get('Idempotency-Key')).toBeTruthy()
  expect(fetcher.mock.calls.some(([url]) => url.includes('activate'))).toBe(false)
})

test('读取当前生效的任意合法参数；仅提交修改的字段并支持单次上限局部覆盖', async () => {
  const currentPolicy = {
    policy_version: 7,
    params: { grace_period_minutes: 20, away_timeout_minutes: 25, max_booking_minutes: { single: 180, daily: 360 } },
  }
  const candidate = { max_booking_minutes: { single: 90 } }
  const fetcher = setup(makeReport(candidate, {}, currentPolicy), currentPolicy)
  const currentPolicySummary = (await screen.findByText('签到宽限期')).closest('dl')!
  expect(within(currentPolicySummary).getByText('20 分钟')).toBeTruthy()
  expect(within(currentPolicySummary).getByText('暂离超时')).toBeTruthy()
  expect(within(currentPolicySummary).getByText('25 分钟')).toBeTruthy()
  expect(within(currentPolicySummary).getByText('单次预约上限')).toBeTruthy()
  expect(within(currentPolicySummary).getByText('180 分钟')).toBeTruthy()
  expect(within(currentPolicySummary).getByText('单日预约上限')).toBeTruthy()
  expect(within(currentPolicySummary).getByText('360 分钟')).toBeTruthy()
  expect(screen.getByLabelText<HTMLInputElement>('候选签到宽限期（分钟）').value).toBe('20')
  expect(screen.getByLabelText<HTMLInputElement>('候选暂离超时（分钟）').value).toBe('25')
  expect(screen.getByLabelText<HTMLInputElement>('候选单次预约上限（分钟）').value).toBe('180')
  expect(screen.getByLabelText<HTMLInputElement>('候选单日预约上限（分钟）').value).toBe('360')
  await selectDates()
  fireEvent.change(screen.getByLabelText('候选单次预约上限（分钟）'), { target: { value: '90' } })
  fireEvent.click(screen.getByRole('button', { name: '发起模拟' }))
  await screen.findByRole('table')
  expect(screen.getByText('政策对比：单次预约上限 180 → 90 分钟')).toBeTruthy()
  const post = fetcher.mock.calls.find(([url, init]) => url.endsWith('/admin/simulations') && init?.method === 'POST')
  expect(JSON.parse(String(post?.[1]?.body))).toEqual({
    baseline: 'current', candidate_params: candidate, window: { from: '2026-11-01', to: '2026-11-29' },
  })
})

test('兼容字段 direction_only 不隐藏已完成重放的指标数值', async () => {
  setup(makeReport(defaultCandidate, { direction_only: true }))
  await start()
  const table = within(await screen.findByRole('table'))
  expect(table.getByText('60%')).toBeTruthy()
  expect(table.getByText('1200 座·分钟')).toBeTruthy()
  expect(table.queryAllByText('趋势对比')).toHaveLength(0)
})

test.each([
  { simulation_id: 'other' },
  { direction_only: undefined },
  { results: makeReport().results.slice(1) },
  { results: [...makeReport().results.slice(0, 3), makeReport().results[0]] },
  { results: makeReport().results.map((row) => ({ ...row, delta: 99 })) },
  { results: makeReport().results.map((row) => row.key === 'effective_utilization' ? { ...row, unit: 'seat_minutes' } : row) },
  { results: makeReport().results.map((row) => row.key === 'missed_check_in_rate' ? { ...row, candidate: 1.2, delta: 1.15 } : row) },
  { results: makeReport().results.map((row) => ({ ...row, key: 'find_seat_failure_rate' })) },
  { candidate: { params: { grace_period_minutes: 25 } } },
  { coverage: 1.2 },
  { data_notes: [42] },
  { model_version: { id: 'invalid' } },
])('畸形或串任务结果不能展示数值或保存：%j', async (overrides) => {
  setup({ ...makeReport(), ...overrides })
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
  await waitFor(() => expect(fetcher.mock.calls.filter(([url]) => url.endsWith('/policies')).length).toBeGreaterThanOrEqual(2))
  await waitFor(() => expect(screen.getByRole<HTMLButtonElement>('button', { name: '保存为政策草稿' }).closest('fieldset')?.disabled).toBe(false))
  const keys = () => fetcher.mock.calls.filter(([url, init]) => url.endsWith('/policies') && init?.method === 'POST').map(([, init]) => new Headers(init?.headers).get('Idempotency-Key'))
  await waitFor(() => expect(keys()).toHaveLength(2))
  expect(keys()[0]).toBe(keys()[1])
  fireEvent.change(screen.getByLabelText('新版本变更理由'), { target: { value: '新的理由' } })
  fireEvent.click(screen.getByRole('button', { name: '保存为政策草稿' }))
  await waitFor(() => expect(keys()).toHaveLength(3))
  expect(keys()[2]).not.toBe(keys()[0])
})

test('串行轮询运行状态，停止查看会中止迟到请求且不取消服务端任务', async () => {
  const fetcher = setup(makeReport(defaultCandidate, { status: 'RUNNING', results: [] }))
  await start()
  await screen.findByText('任务运行中')
  let resolve!: (value: Response) => void
  let signal: AbortSignal | null | undefined
  fetcher.mockImplementation(async (url, init) => {
    if (url.endsWith('/admin/simulations/sim-replay')) {
      signal = init?.signal
      return new Promise<Response>((done) => { resolve = done })
    }
    if (url.endsWith('/admin/simulations/window')) return Response.json({ from: '2026-11-01', to: '2026-11-29' })
    if (url.endsWith('/policies/current')) return Response.json(policy)
    return Response.json(makeReport())
  })
  await waitFor(() => expect(signal).toBeTruthy(), { timeout: 2500 })
  fireEvent.click(screen.getByRole('button', { name: '返回参数' }))
  expect(signal?.aborted).toBe(true)
  await act(async () => { resolve(Response.json(makeReport())) })
  await screen.findByRole('button', { name: '发起模拟' })
  expect(screen.queryByRole('table')).toBeNull()
  expect(fetcher.mock.calls.filter(([, init]) => init?.method === 'DELETE')).toHaveLength(0)
})

test.each([409, 503])('发起模拟 HTTP %s 显示错误，不生成夹具报告', async (status) => {
  const fetcher = setup()
  fetcher.mockImplementation(async (url) => {
    if (url.endsWith('/policies/current')) return Response.json(policy)
    if (url.endsWith('/admin/simulations/window')) return Response.json({ from: '2026-11-01', to: '2026-11-29' })
    return Response.json({ type: 'about:blank', title: '模拟不可用', detail: '模拟暂不可用，请稍后重试。', code: 'SIMULATION_RUNNING', trace_id: 'sim-failure' }, { status })
  })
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
  const fetcher = setup(makeReport(defaultCandidate, { status: 'QUEUED', results: [] }))
  await start()
  await screen.findByText('任务排队中')
  fetcher.mockImplementation(async () => { throw new Error('读取断网') })
  await screen.findByRole('alert', {}, { timeout: 2500 })
  fetcher.mockImplementation(async () => Response.json(makeReport()))
  fireEvent.click(screen.getByRole('button', { name: '重试' }))
  await screen.findByRole('table')
  expect(fetcher.mock.calls.filter(([, init]) => init?.method === 'POST')).toHaveLength(1)
})

test('空历史失败任务显示可操作原因且无保存入口', async () => {
  const reason = '所选日期没有可重放的预约历史，请调整日期区间后重试。'
  setup({ simulation_id: accepted.simulation_id, status: 'FAILED', results: [], data_notes: [reason], direction_only: false })
  await start()
  await screen.findByText(reason)
  expect(screen.queryByRole('table')).toBeNull()
  expect(screen.queryByRole('button', { name: '保存为政策草稿' })).toBeNull()
  expect(screen.queryByText(/请核对服务/)).toBeNull()
})

test('历史窗口为空时不发送模拟并提示先产生记录', async () => {
  const fetcher = setup(makeReport(), policy, { from: '', to: '' })
  await screen.findByText('暂无历史预约记录，无法重放。请先完成预约与签到记录后再试。')
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '发起模拟' }).disabled).toBe(true)
  expect(fetcher.mock.calls.filter(([, init]) => init?.method === 'POST')).toHaveLength(0)
})

test('生效政策缺少模拟必需参数时显示错误，不发送模拟', async () => {
  const fetcher = setup(makeReport(), { policy_version: 8, params: { grace_period_minutes: 70 } })
  await screen.findByRole('alert')
  expect(screen.getByText(/当前生效政策缺少有效的签到宽限期、暂离超时、单次或单日预约上限/)).toBeTruthy()
  expect(fetcher.mock.calls.filter(([, init]) => init?.method === 'POST')).toHaveLength(0)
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
  expect(screen.getByRole('alert').textContent).toContain('UTC')
  fireEvent.change(from, { target: { value: '2026-11-01' } })
  fireEvent.change(to, { target: { value: '2026-11-28' } })
  fireEvent.change(screen.getByLabelText('候选签到宽限期（分钟）'), { target: { value: '30' } })
  fireEvent.submit(form)
  expect(screen.getByRole('alert').textContent).toContain('至少修改一项')
  expect(fetcher.mock.calls.filter(([, init]) => init?.method === 'POST')).toHaveLength(0)
})

test.each([
  ['候选签到宽限期（分钟）', '4'], ['候选签到宽限期（分钟）', '61'], ['候选签到宽限期（分钟）', '45.9'],
  ['候选暂离超时（分钟）', '4'], ['候选暂离超时（分钟）', '61'],
  ['候选单次预约上限（分钟）', '29'], ['候选单次预约上限（分钟）', '241'],
  ['候选单日预约上限（分钟）', '59'], ['候选单日预约上限（分钟）', '721'],
])('非法候选参数 %s=%s 不发送模拟', async (label, value) => {
  const fetcher = setup()
  await selectDates()
  const candidate = screen.getByLabelText(label)
  fireEvent.change(candidate, { target: { value } })
  fireEvent.submit(candidate.closest('form')!)
  expect(screen.getByRole('alert').textContent).toContain('整数')
  expect(fetcher.mock.calls.filter(([, init]) => init?.method === 'POST')).toHaveLength(0)
})
