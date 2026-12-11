import { cleanup, render, screen } from '@testing-library/react'
import { afterEach, expect, test } from 'vitest'
import type { components } from '../api/schema'
import AppealDetails from './AppealDetails'

type Appeal = components['schemas']['Appeal']
const appeal: Appeal = { id: 'appeal-no-show', ledger_entry_id: 'ledger-no-show', status: 'OPEN', reason_type: 'SYSTEM_ERROR', description: '现场设备故障', created_at: '2030-03-18T11:00:00+08:00' }
const evidence: NonNullable<Appeal['evidence']> = { occurred_at: '2030-03-18T10:16:00+08:00', reason_code: 'NO_SHOW', delta: -5, policy_version: 12 }

afterEach(cleanup)

test('历史扣分记录整体缺失时明确标注', () => {
  render(<AppealDetails appeal={appeal} />)
  expect(screen.getByText('历史扣分记录缺失')).toBeTruthy()
  expect(screen.queryByText('历史规则快照缺失')).toBeNull()
})

test('仅规则快照缺失时保留历史事实并明确标注', () => {
  render(<AppealDetails appeal={{ ...appeal, evidence }} />)
  expect(screen.getByText('历史规则快照缺失')).toBeTruthy()
  expect(screen.getByText(/超过签到宽限期未签到/)).toBeTruthy()
  expect(screen.getByText('实际记账值：-5 分')).toBeTruthy()
})

test('历史规则存在时显示快照，未知原因不泄露英文码', () => {
  render(<AppealDetails appeal={{ ...appeal, evidence: { ...evidence, reason_code: 'FUTURE_REASON', rule_snapshot: { code: 'R_NO_SHOW', description: '历史签到规则', delta: -3 } } }} />)
  expect(screen.getByText(/事件：.*计分记录/)).toBeTruthy()
  expect(screen.getByText('事件时规则：历史签到规则 · 规则分值 -3 分')).toBeTruthy()
  expect(screen.getByText('实际记账值：-5 分')).toBeTruthy()
  expect(screen.queryByText(/缺失|FUTURE_REASON|R_NO_SHOW/)).toBeNull()
})
