import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import { clearSession, writeSession } from '../auth/session'
import OpsControlsPage from './OpsControlsPage'

const initial = { policy_version: 12, model_version: 'find-v1', feature_flag: { prediction: true, waitlist: true, oversell: false, llm: false } }
afterEach(() => { cleanup(); clearSession(); vi.unstubAllGlobals(); vi.unstubAllEnvs() })
function setup(role: 'OPERATOR' | 'ADMIN' | 'STUDENT' = 'OPERATOR', flags: unknown = initial) {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  writeSession({ role, access_token: 'controls-tests', expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: role, display_name: role, credit_score: 100 } })
  const fetcher = vi.fn(async (url: string, _init: RequestInit = {}) => url.endsWith('/admin/flags') ? Response.json(flags) : Response.json({ triggered: ['CALENDAR_UNAVAILABLE'], rolling_mae: [{ model_version: 'find-v1', mae: 0.12 }] }))
  vi.stubGlobal('fetch', fetcher)
  render(<MemoryRouter><OpsControlsPage /></MemoryRouter>)
  return fetcher
}
async function edit() {
  fireEvent.click(await screen.findByRole('checkbox', { name: '预测：开启' }))
  fireEvent.change(screen.getByLabelText('开关修改理由'), { target: { value: '降级演练：关闭预测' } })
  fireEvent.click(screen.getByLabelText('我已核对变更及降级影响，确认修改'))
}
test.each(['STUDENT', 'ADMIN'] as const)('%s 不能读取运维开关或漂移', (role) => {
  const fetcher = setup(role)
  expect(screen.queryByRole('heading', { name: '开关与漂移告警' })).toBeNull()
  expect(fetcher).not.toHaveBeenCalled()
})
test('读指针和告警，禁止开启未标定超额与占位 LLM；漂移不补默认值', async () => {
  setup()
  expect((await screen.findByRole<HTMLInputElement>('checkbox', { name: '超额准入：关闭' })).disabled).toBe(true)
  expect(screen.getByRole<HTMLInputElement>('checkbox', { name: 'LLM（本轮占位）：关闭' }).disabled).toBe(true)
  expect(screen.getByText('告警：CALENDAR_UNAVAILABLE')).toBeTruthy()
  expect(screen.getByText(/"mae": 0.12/)).toBeTruthy()
  expect(screen.getAllByText('未提供明细')).toHaveLength(2)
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
    return Response.json(url.endsWith('/admin/flags') ? current : { triggered: [] })
  })
  const form = screen.getByRole('button', { name: '确认修改开关' }).closest('form')!
  fireEvent.submit(form)
  fireEvent.submit(form)
  await waitFor(() => expect(fetcher.mock.calls.filter(([, init]) => init?.method === 'PATCH')).toHaveLength(1))
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '提交中…' }).closest('fieldset')?.disabled).toBe(true)
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '刷新运维状态' }).disabled).toBe(true)
  await act(async () => { finish(Response.json(target)); await delayed })
  await screen.findByText(/服务端已确认目标开关/)
  await screen.findByRole('checkbox', { name: '预测：关闭' })
  expect(document.activeElement?.getAttribute('role')).toBe('status')
  const [, init] = fetcher.mock.calls.find(([, init]) => init?.method === 'PATCH')!
  expect(JSON.parse(String(init?.body))).toEqual({ feature_flag: target.feature_flag, reason: '降级演练：关闭预测' })
})
test('并发变更先刷新核对，不覆盖其他操作者的开关', async () => {
  const fetcher = setup()
  await edit()
  fetcher.mockImplementation(async () => Response.json({ ...initial, feature_flag: { ...initial.feature_flag, waitlist: false } }))
  fireEvent.click(screen.getByRole('button', { name: '确认修改开关' }))
  await screen.findByRole('alert')
  expect(fetcher.mock.calls.filter(([, init]) => init?.method === 'PATCH')).toHaveLength(0)
})
test('服务端原已开启超额时允许一键选择关闭，不允许伪报已成功', async () => {
  const flags = { ...initial, feature_flag: { ...initial.feature_flag, oversell: true } }
  const fetcher = setup('OPERATOR', flags)
  fireEvent.click(await screen.findByRole('checkbox', { name: '超额准入：开启' }))
  fireEvent.change(screen.getByLabelText('开关修改理由'), { target: { value: '安全回退' } })
  fireEvent.click(screen.getByLabelText('我已核对变更及降级影响，确认修改'))
  fireEvent.click(screen.getByRole('button', { name: '确认修改开关' }))
  await screen.findByRole('alert')
  expect(screen.queryByText(/服务端已确认目标开关/)).toBeNull()
  expect(fetcher.mock.calls.some(([, init]) => init?.method === 'PATCH')).toBe(true)
})
test('开关缺字段或漂移空对象不得显示正常状态', async () => {
  const fetcher = setup('OPERATOR', { ...initial, feature_flag: { prediction: false } })
  await screen.findByRole('alert')
  expect(screen.queryByRole('button', { name: '确认修改开关' })).toBeNull()
  fetcher.mockImplementation(async (url) => Response.json(url.endsWith('/admin/flags') ? initial : {}))
  fireEvent.click(screen.getByRole('button', { name: '刷新运维状态' }))
  await screen.findByRole('checkbox', { name: '预测：开启' })
  await screen.findByRole('alert')
  expect(screen.queryByText('服务端本次未报告触发项；不代表所有端口健康。')).toBeNull()
})
test('PATCH 失败保留理由与确认，不自动重试写入', async () => {
  const fetcher = setup()
  await edit()
  fetcher.mockImplementation(async (url, init?: RequestInit) => {
    if (init?.method === 'PATCH') throw new Error('断网')
    return Response.json(url.endsWith('/admin/flags') ? initial : { triggered: [] })
  })
  fireEvent.click(screen.getByRole('button', { name: '确认修改开关' }))
  await screen.findByRole('alert')
  expect(screen.getByLabelText<HTMLInputElement>('开关修改理由').value).toBe('降级演练：关闭预测')
  expect(screen.getByLabelText<HTMLInputElement>('我已核对变更及降级影响，确认修改').checked).toBe(true)
  expect(fetcher.mock.calls.filter(([, init]) => init?.method === 'PATCH')).toHaveLength(1)
})
