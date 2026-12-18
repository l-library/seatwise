import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import type { components } from '../../api/schema'
import { clearSession, writeSession } from '../../auth/session'
import AdminAppealsPage from './AdminAppealsPage'

type Appeal = components['schemas']['Appeal']

afterEach(() => { cleanup(); clearSession(); vi.unstubAllEnvs(); vi.unstubAllGlobals() })

function adminSession() {
  writeSession({ role: 'ADMIN', access_token: 'admin-token', expires_at: new Date(Date.now() + 3_600_000).toISOString(),
    user: { id: 'admin', display_name: '管理员', credit_score: 100 } })
}

function makeAppeal(index: number): Appeal {
  return { id: `ap_${index}`, ledger_entry_id: `cle_${index}`, status: 'OPEN', reason_type: 'SYSTEM_ERROR',
    description: `申诉说明 ${index}`, created_at: '2030-03-18T11:00:00+08:00' }
}

test('多条申诉可同时展开，编号使用短号，关闭或裁决只影响对应条目', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  adminSession()
  const appeals = [makeAppeal(1), makeAppeal(2)]
  const evidence: NonNullable<Appeal['evidence']> = {
    occurred_at: '2030-03-18T10:16:00+08:00', reason_code: 'NO_SHOW', delta: -5, policy_version: 12,
  }
  const fetchMock = vi.fn(async (url: string, init?: RequestInit) => {
    const parsed = new URL(url, 'http://localhost')
    const path = parsed.pathname
    if (path === '/api/v1/admin/appeals') {
      const status = parsed.searchParams.get('status')
      const items = status ? appeals.filter((appeal) => appeal.status === status) : appeals
      return Response.json({ items, page: 0, size: 20, total: items.length })
    }
    const detailMatch = /^\/api\/v1\/appeals\/(ap_\d+)$/.exec(path)
    if (detailMatch) {
      const appeal = appeals.find((item) => item.id === detailMatch[1])
      return appeal ? Response.json({ ...appeal, evidence }) : problem(404, 'NOT_FOUND', '未找到申诉。')
    }
    const decisionMatch = /^\/api\/v1\/admin\/appeals\/(ap_\d+)\/decision$/.exec(path)
    if (decisionMatch && init?.method === 'POST') {
      const index = appeals.findIndex((item) => item.id === decisionMatch[1])
      if (index < 0) return problem(404, 'NOT_FOUND', '未找到申诉。')
      appeals[index] = { ...appeals[index], status: 'REVERSED', reply: '已核实申诉事实', decided_by: 'admin', decided_at: '2030-03-18T12:00:00+08:00' }
      return Response.json(appeals[index])
    }
    return problem(404, 'NOT_FOUND', '未找到资源。')
  })
  vi.stubGlobal('fetch', fetchMock)
  render(<MemoryRouter><AdminAppealsPage /></MemoryRouter>)

  const button1 = await screen.findByRole('button', { name: '处理详情 #1' })
  const button2 = screen.getByRole('button', { name: '处理详情 #2' })
  expect(screen.getByText('申诉 #1')).toBeTruthy()
  expect(screen.getByText('申诉 #2')).toBeTruthy()
  expect(screen.queryByText(/ap_/)).toBeNull()
  expect(button1.getAttribute('aria-expanded')).toBe('false')
  expect(button2.getAttribute('aria-expanded')).toBe('false')

  fireEvent.click(button1)
  expect(await screen.findByText('申诉说明 1')).toBeTruthy()
  fireEvent.click(button2)
  expect(await screen.findByText('申诉说明 2')).toBeTruthy()
  expect(screen.getByText('申诉说明 1')).toBeTruthy()
  expect(screen.getAllByText('查看扣分事实与历史规则')).toHaveLength(2)
  expect(button1.getAttribute('aria-expanded')).toBe('true')
  expect(button2.getAttribute('aria-expanded')).toBe('true')
  expect(screen.getAllByRole('article').some((article) => article.textContent?.includes('·'))).toBe(false)

  fireEvent.click(button1)
  expect(screen.queryByText('申诉说明 1')).toBeNull()
  expect(screen.getByText('申诉说明 2')).toBeTruthy()
  expect(button1.getAttribute('aria-expanded')).toBe('false')
  fireEvent.click(button1)
  expect(await screen.findByText('申诉说明 1')).toBeTruthy()

  const article2 = button2.closest('article')!
  fireEvent.click(within(article2).getByRole('button', { name: '填入回复模板' }))
  fireEvent.click(within(article2).getByRole('checkbox', { name: '确认纠正扣分并退还分值' }))
  fireEvent.click(within(article2).getByRole('button', { name: '提交裁决' }))
  await screen.findByText('裁决已提交并留痕。')
  await waitFor(() => expect(screen.queryByRole('button', { name: '处理详情 #2' })).toBeNull())
  expect(screen.getByText('申诉说明 1')).toBeTruthy()
  expect(screen.getByRole('button', { name: '处理详情 #1' }).getAttribute('aria-expanded')).toBe('true')
  const receipt = screen.getByText('裁决已提交并留痕。').closest('section')!
  expect(within(receipt).getByText('申诉 #2')).toBeTruthy()
  expect(within(receipt).getByText('处理结果：已核实申诉事实')).toBeTruthy()
  expect(screen.queryByText(/ap_/)).toBeNull()
})

test('切换状态或分页会收起已展开的申诉并回到第一页', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  adminSession()
  const appeals = Array.from({ length: 22 }, (_, index) => makeAppeal(index + 1))
  const listUrls: string[] = []
  const fetchMock = vi.fn(async (url: string) => {
    const parsed = new URL(url, 'http://localhost')
    if (parsed.pathname === '/api/v1/admin/appeals') {
      listUrls.push(url)
      const page = Number(parsed.searchParams.get('page') ?? '0')
      const status = parsed.searchParams.get('status')
      const filtered = status ? appeals.filter((appeal) => appeal.status === status) : appeals
      const items = filtered.slice(page * 20, page * 20 + 20)
      return Response.json({ items, page, size: 20, total: filtered.length })
    }
    const detailMatch = /^\/api\/v1\/appeals\/(ap_\d+)$/.exec(parsed.pathname)
    if (detailMatch) {
      const appeal = appeals.find((item) => item.id === detailMatch[1])
      return appeal ? Response.json(appeal) : problem(404, 'NOT_FOUND', '未找到申诉。')
    }
    return problem(404, 'NOT_FOUND', '未找到资源。')
  })
  vi.stubGlobal('fetch', fetchMock)
  render(<MemoryRouter><AdminAppealsPage /></MemoryRouter>)

  fireEvent.click(await screen.findByRole('button', { name: '处理详情 #1' }))
  expect(await screen.findByText('申诉说明 1')).toBeTruthy()
  fireEvent.click(screen.getByRole('button', { name: '下一页' }))
  const pageTwoButton = await screen.findByRole('button', { name: '处理详情 #21' })
  expect(screen.queryByText('申诉说明 1')).toBeNull()
  expect(pageTwoButton.getAttribute('aria-expanded')).toBe('false')
  expect(listUrls.at(-1)).toContain('page=1')

  fireEvent.click(pageTwoButton)
  expect(await screen.findByText('申诉说明 21')).toBeTruthy()
  fireEvent.change(screen.getByRole('combobox', { name: '申诉状态' }), { target: { value: '' } })
  expect(await screen.findByRole('button', { name: '处理详情 #1' })).toBeTruthy()
  expect(screen.queryByText('申诉说明 21')).toBeNull()
  const lastListUrl = listUrls.at(-1)!
  expect(lastListUrl).toContain('page=0')
  expect(lastListUrl).not.toContain('status=')
})

test('裁决失败后重试复用同一幂等键', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  adminSession()
  const appeal = makeAppeal(1)
  const keys: string[] = []
  let attempts = 0
  const fetchMock = vi.fn(async (url: string, init?: RequestInit) => {
    const path = new URL(url, 'http://localhost').pathname
    if (path === '/api/v1/admin/appeals') {
      return Response.json({ items: attempts > 0 ? [] : [appeal], page: 0, size: 20, total: attempts > 0 ? 0 : 1 })
    }
    if (path === '/api/v1/appeals/ap_1') return Response.json(appeal)
    if (path === '/api/v1/admin/appeals/ap_1/decision' && init?.method === 'POST') {
      attempts++
      keys.push(new Headers(init.headers).get('Idempotency-Key') ?? '')
      if (attempts === 1) return problem(503, 'SERVICE_UNAVAILABLE', '暂时无法提交裁决。')
      return Response.json({ ...appeal, status: 'REVERSED', reply: '已核实申诉事实', decided_by: 'admin', decided_at: '2030-03-18T12:00:00+08:00' })
    }
    return problem(404, 'NOT_FOUND', '未找到资源。')
  })
  vi.stubGlobal('fetch', fetchMock)
  render(<MemoryRouter><AdminAppealsPage /></MemoryRouter>)

  fireEvent.click(await screen.findByRole('button', { name: '处理详情 #1' }))
  await screen.findByText('申诉说明 1')
  fireEvent.click(screen.getByRole('button', { name: '填入回复模板' }))
  fireEvent.click(screen.getByRole('checkbox', { name: '确认纠正扣分并退还分值' }))
  fireEvent.click(screen.getByRole('button', { name: '提交裁决' }))
  await waitFor(() => expect(attempts).toBe(1))
  await screen.findByText('暂时无法提交裁决。')
  fireEvent.click(screen.getByRole('button', { name: '提交裁决' }))
  await screen.findByText('裁决已提交并留痕。')
  expect(keys).toHaveLength(2)
  expect(keys[0]).toBeTruthy()
  expect(keys[1]).toBe(keys[0])
})

test('申诉列表读取失败时展示错误并可重试恢复', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  adminSession()
  let available = false
  vi.stubGlobal('fetch', vi.fn(async (url: string) => {
    if (new URL(url, 'http://localhost').pathname !== '/api/v1/admin/appeals') return problem(404, 'NOT_FOUND', '未找到资源。')
    return available ? Response.json({ items: [makeAppeal(1)], page: 0, size: 20, total: 1 }) : problem(503, 'SERVICE_UNAVAILABLE', '暂时无法读取申诉。')
  }))
  render(<MemoryRouter><AdminAppealsPage /></MemoryRouter>)
  await screen.findByText('暂时无法读取申诉。')
  available = true
  fireEvent.click(screen.getByRole('button', { name: '重试' }))
  expect(await screen.findByRole('button', { name: '处理详情 #1' })).toBeTruthy()
})

function problem(status: number, code: string, detail: string) {
  return Response.json({ type: 'about:blank', title: code, status, code, detail, trace_id: 'trace-appeal' },
    { status, headers: { 'Content-Type': 'application/problem+json' } })
}
