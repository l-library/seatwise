import { cleanup, fireEvent, render, screen, within } from '@testing-library/react'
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
  const summary = screen.getByRole('heading', { name: '当前生效设置' }).closest('section')!
  expect(within(summary).getByText('签到宽限期')).toBeTruthy()
  expect(within(summary).getByText('15 分钟')).toBeTruthy()
  expect(within(summary).getByText('最低信用分')).toBeTruthy()
  expect(within(summary).getByText('60 分')).toBeTruthy()
  expect(within(summary).getByText('超额比例上限')).toBeTruthy()
  expect(within(summary).getByText('5%')).toBeTruthy()
  expect(within(summary).getByText('单次上限')).toBeTruthy()
  expect(within(summary).getByText('240 分钟')).toBeTruthy()
  expect(within(summary).getByText('当日上限')).toBeTruthy()
  expect(within(summary).getByText('480 分钟')).toBeTruthy()
  for (const label of ['签到宽限期（分钟）', '单次时长上限（分钟）', '当日时长上限（分钟）', '预约所需最低信用分', '超额预约比例上限（%）', '每个时段最多候补人数', '候补获位后确认时限（分钟）', '第 1 档：信用达到（分）', '高峰期轮换间隔（分钟）']) {
    expect(screen.getByRole('spinbutton', { name: label })).toBeTruthy()
  }
  expect(screen.getByRole('group', { name: '计分规则' }).querySelectorAll('input')).toHaveLength(5)
  fireEvent.change(delta, { target: { value: '-7' } })
  fireEvent.change(screen.getByRole('textbox', { name: '草稿变更理由' }), { target: { value: '调整演示扣分' } })
  fireEvent.click(screen.getByRole('button', { name: '保存为草稿' }))
  await screen.findByText('版本 13 已保存为草稿，未生效。')
  const draftRow = (await screen.findByText('版本 13')).closest('li')!
  expect(draftRow.textContent).not.toContain('·')
  expect(within(draftRow).getByText('状态：草稿')).toBeTruthy()
  expect(within(draftRow).getByText('变更理由：调整演示扣分')).toBeTruthy()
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
  await screen.findByText('暂未读取到完整政策参数，暂时无法新建草稿。')
  expect(screen.queryByRole('button', { name: '保存为草稿' })).toBeNull()
  expect(screen.queryByRole('spinbutton', { name: '签到宽限期（分钟）' })).toBeNull()
  available = true
  fireEvent.click(screen.getByRole('button', { name: '重试' }))
  expect((await screen.findByRole<HTMLInputElement>('spinbutton', { name: '签到宽限期（分钟）' })).value).toBe('20')
  expect(screen.getByRole('button', { name: '保存为草稿' })).toBeTruthy()
  expect(screen.queryByText('暂未读取到完整政策参数，暂时无法新建草稿。')).toBeNull()
})

test('政策页按分组展示摘要与锚点，所有字段可编辑并一次性保存为草稿', async () => {
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  writeSession({ access_token: 'admin-policy', role: 'ADMIN', expires_at: new Date(Date.now() + 3_600_000).toISOString(),
    user: { id: 'admin', display_name: '管理员', credit_score: 100 } })
  const current = { policy_version: 5, effective_at: '2030-03-01T00:00:00+08:00', public_params: {},
    params: { grace_period_minutes: 30, credit_threshold: 60, oversell_ratio_max: 0.05,
      waitlist_capacity_per_slot: 20, waitlist_confirm_timeout_minutes: 10, peak_rotation_interval_minutes: 120,
      max_booking_minutes: { single: 240, daily: 480 },
      credit_priority_tiers: [{ min_score: 95, advance_booking_hours: 72 }, { min_score: 85, advance_booking_hours: 48 }],
      credit_rule_deltas: {} } }
  const rules = { items: [
    { code: 'R_NO_SHOW', description: '超过宽限期未签到', delta: -5 },
    { code: 'R_AWAY_TIMEOUT', description: '暂离超时未返回', delta: -2 },
    { code: 'R_CHECK_OUT', description: '按时签退', delta: 1 },
    { code: 'R_SESSION_END', description: '时段结束', delta: 0 },
    { code: 'R_USER_CANCEL', description: '用户取消', delta: 0 },
  ] }
  const versions = { items: [{ policy_version: 5, status: 'ACTIVE', effective_at: '2030-03-01T00:00:00+08:00', reason: '初始版本' }], page: 0, size: 20, total: 1 }
  const posts: unknown[] = []
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    const path = new URL(url, 'http://localhost').pathname
    if (path === '/api/v1/policies/current') return Response.json(current)
    if (path === '/api/v1/credit/rules') return Response.json(rules)
    if (path === '/api/v1/policies' && init?.method === 'POST') {
      posts.push(JSON.parse(String(init.body)))
      return Response.json({ policy_version: 6 })
    }
    if (path === '/api/v1/policies') return Response.json(versions)
    return Response.json({ type: 'about:blank', title: 'NOT_FOUND', status: 404, code: 'NOT_FOUND', detail: '未找到资源。', trace_id: 'trace-policy' },
      { status: 404, headers: { 'Content-Type': 'application/problem+json' } })
  }))
  render(<MemoryRouter><PolicyPage /></MemoryRouter>)

  const grace = await screen.findByRole('spinbutton', { name: '签到宽限期（分钟）' })
  const summary = screen.getByRole('heading', { name: '当前生效设置' }).closest('section')!
  expect(within(summary).getByText('签到宽限期')).toBeTruthy()
  expect(within(summary).getByText('30 分钟')).toBeTruthy()
  expect(within(summary).getByText('最低信用分')).toBeTruthy()
  expect(within(summary).getByText('60 分')).toBeTruthy()
  expect(within(summary).getByText('超额比例上限')).toBeTruthy()
  expect(within(summary).getByText('5%')).toBeTruthy()
  expect(within(summary).getByText('单次上限')).toBeTruthy()
  expect(within(summary).getByText('240 分钟')).toBeTruthy()
  expect(within(summary).getByText('当日上限')).toBeTruthy()
  expect(within(summary).getByText('480 分钟')).toBeTruthy()

  const nav = screen.getByRole('navigation', { name: '政策表单导航' })
  for (const [title, id] of [['预约与签到规则', 'policy-booking'], ['预约时长与候补', 'policy-duration'],
    ['信用优先预约', 'policy-credit'], ['计分规则', 'policy-scoring'], ['草稿与保存', 'policy-draft']] as const) {
    const link = within(nav).getByRole('link', { name: title })
    expect(link.getAttribute('href')).toBe(`#${id}`)
    const section = document.getElementById(id)!
    expect(section).toBeTruthy()
    expect(screen.getByRole('group', { name: title })).toBe(section)
    expect(within(section).getByRole('heading', { name: title })).toBeTruthy()
  }
  const versionCard = screen.getByRole('heading', { name: '政策版本' }).closest('div')!
  const versionRow = within(versionCard).getByText('版本 5').closest('li')!
  expect(versionRow.textContent).not.toContain('·')
  expect(within(versionRow).getByText('状态：生效中')).toBeTruthy()
  expect(within(versionRow).getByText(/生效时间：/)).toBeTruthy()
  expect(within(versionRow).getByText('变更理由：初始版本')).toBeTruthy()

  fireEvent.change(grace, { target: { value: '20' } })
  fireEvent.change(screen.getByRole('spinbutton', { name: '预约所需最低信用分' }), { target: { value: '70' } })
  fireEvent.change(screen.getByRole('spinbutton', { name: '超额预约比例上限（%）' }), { target: { value: '8' } })
  fireEvent.change(screen.getByRole('spinbutton', { name: '每个时段最多候补人数' }), { target: { value: '25' } })
  fireEvent.change(screen.getByRole('spinbutton', { name: '候补获位后确认时限（分钟）' }), { target: { value: '15' } })
  fireEvent.change(screen.getByRole('spinbutton', { name: '高峰期轮换间隔（分钟）' }), { target: { value: '90' } })
  fireEvent.change(screen.getByRole('spinbutton', { name: '单次时长上限（分钟）' }), { target: { value: '300' } })
  fireEvent.change(screen.getByRole('spinbutton', { name: '当日时长上限（分钟）' }), { target: { value: '240' } })
  fireEvent.click(screen.getByRole('button', { name: '添加优先级' }))
  fireEvent.change(screen.getByRole('spinbutton', { name: '第 3 档：信用达到（分）' }), { target: { value: '90' } })
  fireEvent.change(screen.getByRole('spinbutton', { name: '第 3 档：可提前预约（小时）' }), { target: { value: '24' } })
  fireEvent.click(screen.getByRole('button', { name: '移除第 2 档' }))
  expect((screen.getByRole('spinbutton', { name: '第 2 档：信用达到（分）' }) as HTMLInputElement).value).toBe('90')
  fireEvent.change(screen.getByRole('spinbutton', { name: '超过宽限期未签到（分）' }), { target: { value: '-6' } })
  fireEvent.change(screen.getByRole('textbox', { name: '草稿变更理由' }), { target: { value: '一次性调整分组参数' } })

  fireEvent.click(screen.getByRole('button', { name: '保存为草稿' }))
  await screen.findByText('时长必须为 30 分钟整数倍，且当日上限不得小于单次上限。')
  expect(posts).toHaveLength(0)
  fireEvent.change(screen.getByRole('spinbutton', { name: '单次时长上限（分钟）' }), { target: { value: '180' } })
  fireEvent.change(screen.getByRole('spinbutton', { name: '当日时长上限（分钟）' }), { target: { value: '360' } })
  fireEvent.click(screen.getByRole('button', { name: '保存为草稿' }))
  await screen.findByText('版本 6 已保存为草稿，未生效。')
  expect(posts).toHaveLength(1)
  expect(posts[0]).toEqual({ params: {
    grace_period_minutes: 20,
    credit_threshold: 70,
    oversell_ratio_max: 0.08,
    waitlist_capacity_per_slot: 25,
    waitlist_confirm_timeout_minutes: 15,
    peak_rotation_interval_minutes: 90,
    max_booking_minutes: { single: 180, daily: 360 },
    credit_priority_tiers: [{ min_score: 95, advance_booking_hours: 72 }, { min_score: 90, advance_booking_hours: 24 }],
    credit_rule_deltas: { R_NO_SHOW: -6 },
  }, reason: '一次性调整分组参数' })
})
