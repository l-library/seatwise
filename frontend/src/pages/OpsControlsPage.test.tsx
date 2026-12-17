import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import { clearSession, writeSession } from '../auth/session'
import OpsControlsPage from './OpsControlsPage'

const initial = { policy_version: 12, model_version: 'find-v1', feature_flag: { prediction: true, waitlist: true, oversell: false, llm: false } }
const drift = {
  generated_at: '2026-12-17T05:00:00Z',
  rolling_mae: [{
    model_version: 'd1-2026w51', family: 'OCCUPANCY', status: 'TRIGGERED', assumption_only: false, proxy_metric: true,
    threshold: 0.1, mae: 0.3, days_observed: 5, consecutive_exceeded_days: 5, reason: null,
    days: [{ date: '2026-12-12', status: 'OBSERVED', observations: 10, mae: 0.3, exceeded: true }],
  }],
  share_shift: [{
    group_type: 'zone', status: 'TRIGGERED', proxy_metric: true, window_from: '2026-12-10', window_to: '2026-12-17',
    baseline_from: '2026-12-03', baseline_to: '2026-12-10', threshold_pp: 10, max_shift_pp: 60,
    items: [{ zone_id: 'KTH Library', recent_share: 0.2, baseline_share: 0.8, shift_pp: 60, exceeded: true }], reason: null,
  }],
  port_health: [{
    port: 'kth_term_calendar', status: 'TRIGGERED', available: false, as_of: '2026-11-01', valid_until: '2026-12-03',
    expired_days: 14, threshold_days: 7, exceeded: true, reason: 'CALENDAR_EXPIRED',
  }],
  triggered: ['ROLLING_MAE_EXCEEDED', 'SHARE_SHIFT_EXCEEDED', 'CALENDAR_PORT_UNAVAILABLE'],
}
afterEach(() => { cleanup(); clearSession(); vi.unstubAllGlobals(); vi.unstubAllEnvs() })
function setup(role: 'OPERATOR' | 'ADMIN' | 'STUDENT' = 'OPERATOR', flags: unknown = initial) {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  writeSession({ role, access_token: 'controls-tests', expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: role, display_name: role, credit_score: 100 } })
  const fetcher = vi.fn(async (url: string, _init: RequestInit = {}) => url.endsWith('/admin/flags') ? Response.json(flags) : Response.json(drift))
  vi.stubGlobal('fetch', fetcher)
  render(<MemoryRouter><OpsControlsPage /></MemoryRouter>)
  return fetcher
}
async function edit() {
  fireEvent.click(await screen.findByRole('checkbox', { name: '启用预测' }))
  fireEvent.change(screen.getByLabelText('开关修改理由'), { target: { value: '降级演练：关闭预测' } })
}
test.each(['STUDENT', 'ADMIN'] as const)('%s 不能读取运维开关或漂移', (role) => {
  const fetcher = setup(role)
  expect(screen.queryByRole('heading', { name: '运行状态' })).toBeNull()
  expect(fetcher).not.toHaveBeenCalled()
})
test('当前状态与告警使用业务语言，不展示禁用操作、代码或原始时间戳', async () => {
  setup()
  await screen.findByRole('checkbox', { name: '启用预测' })
  const oversell = screen.getByText('超额预约').closest('div')!
  expect(within(oversell).getByText('未启用')).toBeTruthy()
  expect(within(oversell).getByText('完成超额预约安全验证后可用')).toBeTruthy()
  expect(screen.queryByRole('checkbox', { name: /超额|LLM/ })).toBeNull()
  for (const text of ['告警：预测误差连续5天超标', '告警：区域使用分布变化较大', '告警：校历数据已过期7天',
    '平均误差：30.0 个百分点', '最大变化：60 个百分点', '已过期 14 天']) expect(screen.getByText(text)).toBeTruthy()
  expect(screen.getByText(/报告生成时间：.*13:00/)).toBeTruthy()
  expect(screen.queryByText(/ROLLING_MAE|SHARE_SHIFT|CALENDAR_PORT|2026-12-17T05:00|本轮|不代表/)).toBeNull()
})
test('确认后 PATCH 只提交功能开关和理由，不覆盖政策/模型指针，成功重读', async () => {
  const fetcher = setup()
  await edit()
  const target = { ...initial, feature_flag: { ...initial.feature_flag, prediction: false } }
  let current = initial
  let finish!: (value: Response) => void
  const delayed = new Promise<Response>((done) => { finish = done })
  fetcher.mockImplementation(async (url: string, init?: RequestInit) => {
    if (init?.method === 'PATCH') { current = target; return delayed }
    return Response.json(url.endsWith('/admin/flags') ? current : drift)
  })
  const form = screen.getByRole('button', { name: '保存开关变更' }).closest('form')!
  fireEvent.submit(form)
  fireEvent.submit(form)
  await waitFor(() => expect(fetcher.mock.calls.filter(([, init]) => init?.method === 'PATCH')).toHaveLength(1))
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '提交中…' }).closest('fieldset')?.disabled).toBe(true)
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '刷新运维状态' }).disabled).toBe(true)
  await act(async () => { finish(Response.json(target)); await delayed })
  await screen.findByText(/开关已保存/)
  expect((await screen.findByRole<HTMLInputElement>('checkbox', { name: '启用预测' })).checked).toBe(false)
  expect(document.activeElement?.getAttribute('role')).toBe('status')
  const [, init] = fetcher.mock.calls.find(([, init]) => init?.method === 'PATCH')!
  expect(JSON.parse(String(init?.body))).toEqual({ feature_flag: target.feature_flag, reason: '降级演练：关闭预测' })
})
test('并发变更先刷新核对，不覆盖其他操作者的开关', async () => {
  const fetcher = setup()
  await edit()
  fetcher.mockImplementation(async () => Response.json({ ...initial, feature_flag: { ...initial.feature_flag, waitlist: false } }))
  fireEvent.click(screen.getByRole('button', { name: '保存开关变更' }))
  await screen.findByRole('alert')
  expect(fetcher.mock.calls.filter(([, init]) => init?.method === 'PATCH')).toHaveLength(0)
})
test('服务端原已开启超额时允许一键选择关闭，不允许伪报已成功', async () => {
  const flags = { ...initial, feature_flag: { ...initial.feature_flag, oversell: true } }
  const fetcher = setup('OPERATOR', flags)
  fireEvent.click(await screen.findByRole('checkbox', { name: '启用超额预约' }))
  fireEvent.change(screen.getByLabelText('开关修改理由'), { target: { value: '安全回退' } })
  fireEvent.click(screen.getByRole('button', { name: '保存开关变更' }))
  await screen.findByRole('alert')
  expect(screen.queryByText(/开关已保存/)).toBeNull()
  expect(fetcher.mock.calls.some(([, init]) => init?.method === 'PATCH')).toBe(true)
})
test('开关缺字段或漂移空对象不得显示正常状态', async () => {
  const fetcher = setup('OPERATOR', { ...initial, feature_flag: { prediction: false } })
  await screen.findByRole('alert')
  expect(screen.queryByRole('button', { name: '保存开关变更' })).toBeNull()
  fetcher.mockImplementation(async (url) => Response.json(url.endsWith('/admin/flags') ? initial : {}))
  fireEvent.click(screen.getByRole('button', { name: '刷新运维状态' }))
  await screen.findByRole('checkbox', { name: '启用预测' })
  await screen.findByText('监测数据读取失败，请刷新。')
  expect(screen.queryByText('服务端本次未报告触发项；不代表所有端口健康。')).toBeNull()
})
test('漂移嵌套字段缺失或类型错误时显示错误，不能用默认值伪装', async () => {
  const fetcher = setup()
  await screen.findByText('平均误差：30.0 个百分点')
  fetcher.mockImplementation(async (url) => Response.json(url.endsWith('/admin/flags') ? initial : {
    ...drift,
    rolling_mae: [{ ...drift.rolling_mae[0], threshold: undefined }],
  }))
  fireEvent.click(screen.getByRole('button', { name: '刷新运维状态' }))
  await screen.findByText('监测数据读取失败，请刷新。')
  expect(screen.queryByText(/平均误差：/)).toBeNull()
})
test('PATCH 失败保留理由与确认，不自动重试写入', async () => {
  const fetcher = setup()
  await edit()
  fetcher.mockImplementation(async (url, init?: RequestInit) => {
    if (init?.method === 'PATCH') throw new Error('断网')
    return Response.json(url.endsWith('/admin/flags') ? initial : drift)
  })
  fireEvent.click(screen.getByRole('button', { name: '保存开关变更' }))
  await screen.findByRole('alert')
  expect(screen.getByLabelText<HTMLInputElement>('开关修改理由').value).toBe('降级演练：关闭预测')
  expect(screen.getByRole<HTMLInputElement>('checkbox', { name: '启用预测' }).checked).toBe(false)
  expect(fetcher.mock.calls.filter(([, init]) => init?.method === 'PATCH')).toHaveLength(1)
})
