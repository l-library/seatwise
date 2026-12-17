import { cleanup, fireEvent, render, screen, within } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import { apiGet, apiPost } from '../../api/client'
import { newIdempotencyKey } from '../../api/idempotency'
import { clearSession, writeSession } from '../../auth/session'
import AdminAppealsPage from '../admin/AdminAppealsPage'
import CreditPage from './CreditPage'

afterEach(() => { cleanup(); clearSession(); vi.unstubAllEnvs() })

test('学生申诉、管理员裁决并留痕、历史依据不受政策变化影响', async () => {
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'true')
  const student = await apiPost('/auth/login', { username: 'student', password: 'demo' }, {})
  const admin = await apiPost('/auth/login', { username: 'admin', password: 'demo' }, {})
  const other = await apiPost('/auth/login', { username: 'student2', password: 'demo' }, {})
  writeSession(student)
  const studentScreen = render(<MemoryRouter><CreditPage /></MemoryRouter>)
  expect(await screen.findByRole('heading', { name: '未按时签到 · -5 分' })).toBeTruthy()
  expect(screen.getByText(/初始100分，加上最近180天/)).toBeTruthy()
  expect(screen.getByRole('link', { name: '查看扣分记录并申诉' })).toBeTruthy()
  expect(await screen.findByText('当前预约门槛：60 分（低于 60 分将暂停预约资格）')).toBeTruthy()
  expect(await screen.findByText('超过宽限期未签到：-5 分')).toBeTruthy()
  expect(screen.getByText('超过当时 15 分钟宽限期，未完成签到')).toBeTruthy()
  expect(screen.getByText(/结算后 95 分/)).toBeTruthy()
  expect(screen.queryByText(/（演示）|信用良好/)).toBeNull()
  expect(screen.queryByText(/R_NO_SHOW|NO_SHOW|cle_demo/)).toBeNull()
  fireEvent.click(screen.getByRole('button', { name: '对此记录申诉' }))
  expect(screen.getByText('请说明当时的具体情况，提交后可在本页‘我的申诉’查看处理进度与处理结果。')).toBeTruthy()
  expect(screen.getByText('提示：若按时到馆但系统未记录，请选择‘系统错误’并注明到馆时间与座位号。')).toBeTruthy()
  expect(screen.queryByText(/工作日/)).toBeNull()
  fireEvent.change(screen.getByRole('combobox', { name: '申诉原因' }), { target: { value: 'SYSTEM_ERROR' } })
  fireEvent.change(screen.getByRole('textbox', { name: '情况说明' }), { target: { value: '当时座位码无法读取。' } })
  fireEvent.click(screen.getByRole('button', { name: '提交申诉' }))
  await screen.findByText('申诉已提交，可在我的申诉查看处理结果。')
  const submitted = (await apiGet('/appeals', { token: student.access_token })).items[0]
  const detail = { pathParams: { appeal_id: submitted.id } }
  expect(submitted.evidence).toBeUndefined()
  expect(await screen.findByRole('heading', { name: /系统错误申诉.*待处理.*提交于/ })).toBeTruthy()
  expect(screen.getByRole('button', { name: '收起申诉详情' })).toBeTruthy()
  expect(screen.getAllByRole('heading', { name: /系统错误申诉.*待处理.*提交于/ })).toHaveLength(1)
  expect(screen.getAllByText('当时座位码无法读取。')).toHaveLength(1)
  expect(screen.getByText('申诉记录')).toBeTruthy()
  expect(screen.queryByText(/申诉工单|裁决/)).toBeNull()
  expect(screen.queryByText(new RegExp(submitted.id))).toBeNull()
  expect(screen.queryByText(/ap_/)).toBeNull()
  await expect(apiGet('/appeals/{appeal_id}', { ...detail, token: other.access_token })).rejects.toMatchObject({ status: 403 })
  await expect(apiGet('/admin/appeals', { token: other.access_token })).rejects.toMatchObject({ status: 403 })
  studentScreen.unmount()

  const original = (await apiGet('/credit/ledger', { token: student.access_token })).items[0]
  const draft = await apiPost('/policies', { params: { credit_rule_deltas: { R_NO_SHOW: -8 } }, reason: '变更演示扣分' }, { token: admin.access_token })
  await apiPost('/policies/{version}/activate', { reason: '确认演示', confirm: true }, {
    token: admin.access_token, pathParams: { version: String(draft.policy_version) }, idempotencyKey: newIdempotencyKey(),
  })
  expect((await apiGet('/credit/rules', { token: admin.access_token })).items[0].delta).toBe(-8)
  writeSession(admin)
  const adminScreen = render(<MemoryRouter><AdminAppealsPage /></MemoryRouter>)
  fireEvent.click(await screen.findByRole('button', { name: /处理详情/ }))
  fireEvent.click(await screen.findByText('查看扣分事实与历史规则'))
  expect(screen.getByText(/事件时规则：/).closest('details')?.open).toBe(true)
  expect(screen.getByText(/规则分值 -5 分/)).toBeTruthy()
  expect(screen.getByText(/本次分值：-5 分/)).toBeTruthy()
  fireEvent.click(screen.getByRole('button', { name: '填入回复模板' }))
  fireEvent.click(screen.getByRole('checkbox', { name: '确认纠正扣分并退还分值' }))
  fireEvent.click(screen.getByRole('button', { name: '提交裁决' }))
  await screen.findByText('裁决已提交并留痕。')
  adminScreen.unmount()

  writeSession(student)
  render(<MemoryRouter><CreditPage /></MemoryRouter>)
  await screen.findByText('100', { selector: 'strong' })
  expect(await screen.findByRole('heading', { name: '申诉通过退分 · +5 分' })).toBeTruthy()
  fireEvent.click(await screen.findByRole('button', { name: '查看申诉详情' }))
  const reply = await screen.findByText(/处理结果：已核实申诉事实/)
  const card = within(reply.closest('article')!)
  expect(card.getByText('处理人：admin')).toBeTruthy()
  expect(card.getByText(/处理时间：/)).toBeTruthy()
  expect(screen.queryByText(/申诉工单|裁决/)).toBeNull()
  expect(await screen.findByText('超过宽限期未签到：-8 分')).toBeTruthy()
  const ledger = await apiGet('/credit/ledger', { token: student.access_token })
  expect(ledger.items).toHaveLength(2)
  expect(ledger.items[0]).toMatchObject({ reversal_of: original.id, delta: 5 })
  expect(ledger.items[1]).toEqual({ ...original, appealable: false })
  await expect(apiPost('/appeals', { ledger_entry_id: original.id, reason_type: 'OTHER', description: '重复冲正' }, {
    token: student.access_token, idempotencyKey: newIdempotencyKey(),
  })).rejects.toMatchObject({ status: 403 })
})


test.each([[72, -9, -4], [0, 0, 3]])('信用提示采用真实策略：门槛%s，爽约%s，暂离%s', async (threshold, noShow, away) => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  writeSession({ access_token: 'policy-test', role: 'STUDENT', expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: 'student', display_name: '学生', credit_score: 100 } })
  vi.stubGlobal('fetch', async (url: string) => Response.json(url === '/api/v1/policies/current'
    ? { policy_version: 23, effective_at: new Date().toISOString(), public_params: { credit_threshold: threshold, credit_rule_deltas: { R_NO_SHOW: noShow, R_AWAY_TIMEOUT: away } } }
    : url === '/api/v1/credit/rules' ? { items: [{ code: 'R_NO_SHOW', description: '超过宽限期未签到', delta: noShow }, { code: 'R_AWAY_TIMEOUT', description: '暂离超时未返回', delta: away }] }
      : url === '/api/v1/credit/account' ? { score: 100, window_days: 180, updated_at: new Date().toISOString() }
      : { items: [], page: 0, size: 20, total: 0 }))
  render(<MemoryRouter><CreditPage /></MemoryRouter>)
  expect(await screen.findByText(`当前预约门槛：${threshold} 分（低于 ${threshold} 分将暂停预约资格）`)).toBeTruthy()
  expect(await screen.findByText(`超过宽限期未签到：${noShow > 0 ? '+' : ''}${noShow} 分`)).toBeTruthy()
  expect(screen.getByText(`暂离超时未返回：${away > 0 ? '+' : ''}${away} 分`)).toBeTruthy()
  if (noShow >= 0 || away >= 0) expect(screen.queryByText(/扣减信用分/)).toBeNull()
})

test.each(['missing', 'failure'])('策略未返回可用值时不编造门槛或分值：%s', async (mode) => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  writeSession({ access_token: 'policy-test', role: 'STUDENT', expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: 'student', display_name: '学生', credit_score: 100 } })
  let finish!: (value: Response) => void
  const policy = new Promise<Response>((resolve) => { finish = resolve })
  vi.stubGlobal('fetch', async (url: string) => url === '/api/v1/policies/current' ? policy : Response.json(url === '/api/v1/credit/account'
    ? { score: 100, window_days: 180, updated_at: new Date().toISOString() } : { items: [], page: 0, size: 20, total: 0 }))
  render(<MemoryRouter><CreditPage /></MemoryRouter>)
  await screen.findByText('暂无申诉记录。')
  expect(screen.queryByText(/当前预约门槛|每次爽约（/)).toBeNull()
  finish(mode === 'missing' ? Response.json({ policy_version: 23, public_params: {} }) : Response.json({
    type: 'about:blank', title: '策略暂不可用', status: 503, code: 'INTERNAL_ERROR', detail: '暂时无法读取当前规则。', trace_id: 'policy-failed',
  }, { status: 503, headers: { 'Content-Type': 'application/problem+json' } }))
  if (mode === 'missing') await screen.findByRole('alert')
  else await screen.findByText('服务暂时不可用，请稍后重试。')
  expect(screen.queryByText(/当前预约门槛|每次爽约（/)).toBeNull()
})
