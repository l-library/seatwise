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
  expect(screen.getByText('未找到对应扣分记录')).toBeTruthy()
  expect(screen.queryByText('未找到当时的计分规则')).toBeNull()
})

test('仅规则快照缺失时保留历史事实并明确标注', () => {
  render(<AppealDetails appeal={{ ...appeal, evidence }} />)
  expect(screen.getByText('未找到当时的计分规则')).toBeTruthy()
  expect(screen.getByText(/未按时签到/)).toBeTruthy()
  expect(screen.getByText('本次分值：-5 分')).toBeTruthy()
})

test('历史规则存在时显示快照，未知原因不泄露英文码', () => {
  render(<AppealDetails appeal={{ ...appeal, evidence: { ...evidence, reason_code: 'FUTURE_REASON', rule_snapshot: { code: 'R_NO_SHOW', description: '历史签到规则', delta: -3 } } }} />)
  expect(screen.getByText(/事件时间：/)).toBeTruthy()
  expect(screen.getByText('原因：计分记录')).toBeTruthy()
  expect(screen.getByText(/事件时规则：历史签到规则/)).toBeTruthy()
  expect(screen.getByText(/规则分值 -3 分/)).toBeTruthy()
  expect(screen.getByText('本次分值：-5 分')).toBeTruthy()
  expect(screen.queryByText(/缺失|FUTURE_REASON|R_NO_SHOW|政策版本/)).toBeNull()
})

test('申诉编号显示为短号，无法解析时使用中文兜底且不展示内部 ID', () => {
  const view = render(<AppealDetails appeal={{ ...appeal, id: 'ap_7' }} />)
  expect(view.getByText('申诉 #7')).toBeTruthy()
  expect(view.container.textContent).not.toContain('ap_7')

  view.rerender(<AppealDetails appeal={appeal} />)
  expect(view.getByText('申诉记录')).toBeTruthy()
  expect(view.container.textContent).not.toContain('appeal-no-show')
})
