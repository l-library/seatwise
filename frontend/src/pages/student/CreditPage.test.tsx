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
  expect(await screen.findByRole('heading', { name: /-5 分 · 超过当时 15 分钟宽限期/ })).toBeTruthy()
  expect(screen.getByText(/\/ 100 · 统计窗口/)).toBeTruthy()
  expect(screen.getByText('按时签到与主动离座可保持良好信用；多次爽约或暂离超时将扣减信用分并影响后续预约资格。')).toBeTruthy()
  expect(screen.queryByText(/信用良好|低于 60 分|限制预约/)).toBeNull()
  fireEvent.click(screen.getByText('查看扣分明细'))
  expect(screen.getByText('结算后 95 分').closest('details')?.open).toBe(true)
  expect(screen.queryByText(/R_NO_SHOW|NO_SHOW|cle_demo/)).toBeNull()
  fireEvent.click(screen.getByRole('button', { name: '对此记录申诉' }))
  expect(screen.getByText('请说明当时的具体情况，提交后可在本页‘我的申诉’查看处理进度与裁决结果。')).toBeTruthy()
  expect(screen.queryByText(/工作日/)).toBeNull()
  fireEvent.change(screen.getByRole('combobox', { name: '申诉原因' }), { target: { value: 'SYSTEM_ERROR' } })
  fireEvent.change(screen.getByRole('textbox', { name: '情况说明' }), { target: { value: '当时座位码无法读取。' } })
  fireEvent.click(screen.getByRole('button', { name: '提交申诉' }))
  await screen.findByText('申诉已提交，可在我的申诉查看裁决。')
  const submitted = (await apiGet('/appeals', { token: student.access_token })).items[0]
  const detail = { pathParams: { appeal_id: submitted.id } }
  expect(submitted.evidence).toBeUndefined()
  expect(await screen.findByRole('heading', { name: /系统错误申诉 · 待处理 · 提交于/ })).toBeTruthy()
  expect(screen.getByRole('button', { name: '收起申诉详情' })).toBeTruthy()
  expect(screen.queryByText(new RegExp(submitted.id))).toBeNull()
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
  expect(screen.getByText(/事件时规则：.*规则分值 -5 分/).closest('details')?.open).toBe(true)
  expect(screen.getByText(/实际记账值：-5 分/)).toBeTruthy()
  fireEvent.click(screen.getByRole('button', { name: '填入回复模板' }))
  fireEvent.click(screen.getByRole('checkbox', { name: '确认撤销扣分并追加冲正记录' }))
  fireEvent.click(screen.getByRole('button', { name: '提交裁决' }))
  await screen.findByText('裁决已提交并留痕。')
  adminScreen.unmount()

  writeSession(student)
  render(<MemoryRouter><CreditPage /></MemoryRouter>)
  await screen.findByText('100', { selector: 'strong' })
  expect(await screen.findByText(/\+5 分 ·/)).toBeTruthy()
  fireEvent.click(await screen.findByRole('button', { name: '查看申诉详情' }))
  const reply = await screen.findByText(/裁决回复：已核实申诉事实/)
  const card = within(reply.closest('article')!)
  expect(card.getByText('裁决人：admin')).toBeTruthy()
  expect(card.getByText(/裁决时间：/)).toBeTruthy()
  const ledger = await apiGet('/credit/ledger', { token: student.access_token })
  expect(ledger.items).toHaveLength(2)
  expect(ledger.items[0]).toMatchObject({ reversal_of: original.id, delta: 5 })
  expect(ledger.items[1]).toEqual({ ...original, appealable: false })
  await expect(apiPost('/appeals', { ledger_entry_id: original.id, reason_type: 'OTHER', description: '重复冲正' }, {
    token: student.access_token, idempotencyKey: newIdempotencyKey(),
  })).rejects.toMatchObject({ status: 403 })
})
