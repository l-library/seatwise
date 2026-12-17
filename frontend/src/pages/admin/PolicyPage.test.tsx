import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import { apiGet, apiPost } from '../../api/client'
import { clearSession, writeSession } from '../../auth/session'
import PolicyPage from './PolicyPage'

afterEach(() => { cleanup(); clearSession(); vi.unstubAllEnvs() })

test('八项政策表单与五条动态规则，草稿不生效，显式激活和回滚', async () => {
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'true')
  const session = await apiPost('/auth/login', { username: 'admin', password: 'demo' }, {})
  writeSession(session)
  const opts = { token: session.access_token }
  render(<MemoryRouter><PolicyPage /></MemoryRouter>)
  const delta = await screen.findByRole('spinbutton', { name: /超过宽限期未签到/ })
  for (const label of ['签到宽限期（分钟）', '单次时长上限（分钟）', '当日时长上限（分钟）', '预约所需最低信用分', '超额预约比例上限（%）', '每个时段最多候补人数', '候补获位后确认时限（分钟）', '第 1 档：信用达到（分）', '高峰期轮换间隔（分钟）']) {
    expect(screen.getByRole('spinbutton', { name: label })).toBeTruthy()
  }
  expect(screen.getByText('计分规则').closest('fieldset')?.querySelectorAll('input')).toHaveLength(5)
  fireEvent.change(delta, { target: { value: '-7' } })
  fireEvent.change(screen.getByRole('textbox', { name: '草稿变更理由' }), { target: { value: '调整演示扣分' } })
  fireEvent.click(screen.getByRole('button', { name: '保存为草稿' }))
  await screen.findByText('版本 13 已保存为草稿，未生效。')
  expect((await apiGet('/credit/rules', opts)).items[0].delta).toBe(-5)
  expect((await apiGet('/policies/{version}', { ...opts, pathParams: { version: '13' } })).params?.credit_rule_deltas?.R_NO_SHOW).toBe(-7)
  await expect(apiPost('/policies', { params: { credit_rule_deltas: { UNKNOWN_RULE: -2 } }, reason: '拒绝未知代码' }, opts)).rejects.toMatchObject({ status: 400 })

  async function activate(button: string, version: number) {
    fireEvent.click(await screen.findByRole('button', { name: button }))
    fireEvent.change(screen.getByRole('textbox', { name: '生效理由' }), { target: { value: '验证审批流程' } })
    fireEvent.click(screen.getByRole('checkbox', { name: '确认切换生效版本' }))
    fireEvent.click(screen.getByRole('button', { name: '确认生效' }))
    await screen.findByText(`版本 ${version} 已生效。`)
  }
  await activate('激活版本 13', 13)
  expect((await apiGet('/credit/rules', opts)).items[0].delta).toBe(-7)
  await activate('回滚到版本 12', 12)
  expect((await apiGet('/credit/rules', opts)).items[0].delta).toBe(-5)
})


test('全量参数缺失时不挂载草稿表单，重试读到参数后恢复编辑', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  writeSession({ access_token: 'admin-params', role: 'ADMIN', expires_at: new Date(Date.now() + 3_600_000).toISOString(),
    user: { id: 'admin', display_name: '管理员', credit_score: 100 } })
  let available = false
  vi.stubGlobal('fetch', async (url: string) => Response.json(url === '/api/v1/policies/current'
    ? { policy_version: 12, effective_at: '2030-03-01T00:00:00+08:00', public_params: {},
      ...(available ? { params: { grace_period_minutes: 20 } } : {}) }
    : { items: [], page: 0, size: 20, total: 0 }))
  render(<MemoryRouter><PolicyPage /></MemoryRouter>)
  await screen.findByText('未返回完整政策参数，暂时无法新建草稿。')
  expect(screen.queryByRole('button', { name: '保存为草稿' })).toBeNull()
  expect(screen.queryByRole('spinbutton', { name: '签到宽限期（分钟）' })).toBeNull()
  available = true
  fireEvent.click(screen.getByRole('button', { name: '重试' }))
  expect((await screen.findByRole<HTMLInputElement>('spinbutton', { name: '签到宽限期（分钟）' })).value).toBe('20')
  expect(screen.getByRole('button', { name: '保存为草稿' })).toBeTruthy()
  expect(screen.queryByText('未返回完整政策参数，暂时无法新建草稿。')).toBeNull()
})
