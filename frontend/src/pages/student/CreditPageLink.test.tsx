import { cleanup, render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import { apiPost } from '../../api/client'
import type { components } from '../../api/schema'
import { clearSession, writeSession } from '../../auth/session'
import CreditPage from './CreditPage'

afterEach(() => { cleanup(); clearSession(); vi.unstubAllEnvs(); vi.unstubAllGlobals() })

function session() {
  writeSession({ access_token: 'credit-link-test', role: 'STUDENT', expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: 'student', display_name: '学生', credit_score: 100 } })
}

function ledgerEntry(index: number, overrides: Partial<components['schemas']['CreditLedgerEntry']> = {}): components['schemas']['CreditLedgerEntry'] {
  return {
    id: `cle_${index}`, occurred_at: new Date(Date.UTC(2030, 2, 28, 10, 0, index)).toISOString(),
    rule_code: 'R_NO_SHOW', reason_code: 'NO_SHOW', delta: -5, score_after: 95,
    appealable: true, description: `计分记录 ${index}`, ...overrides,
  }
}

function stubCreditApi(entries: components['schemas']['CreditLedgerEntry'][]) {
  const fetcher = vi.fn(async (url: string) => {
    const parsed = new URL(url, 'http://seatwise.test')
    const path = parsed.pathname.replace(/^\/api\/v1/, '')
    if (path === '/credit/account') return Response.json({ score: 95, tier: 'NORMAL', window_days: 180, next_tier_score: null, updated_at: '2030-03-28T10:00:00Z' })
    if (path === '/policies/current') return Response.json({ public_params: { credit_threshold: 60 } })
    if (path === '/credit/rules') return Response.json({ items: [] })
    if (path === '/appeals') return Response.json({ items: [], page: 0, size: 20, total: 0 })
    if (path === '/credit/ledger') {
      const page = Number(parsed.searchParams.get('page') ?? '0')
      const size = 20
      return Response.json({ items: entries.slice(page * size, (page + 1) * size), page, size, total: entries.length })
    }
    return Response.json({ title: '未找到', status: 404, code: 'NOT_FOUND', detail: '缺少测试响应', trace_id: 'link-test' }, { status: 404, headers: { 'Content-Type': 'application/problem+json' } })
  })
  vi.stubGlobal('fetch', fetcher)
  return fetcher
}

function ledgerRequestUrls(fetcher: ReturnType<typeof stubCreditApi>) {
  return fetcher.mock.calls.map(([url]) => url).filter((url) => url.startsWith('/api/v1/credit/ledger?'))
}

test('预约卡片深链进入信用页时高亮对应记录并直接打开申诉表单', async () => {
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'true')
  const student = await apiPost('/auth/login', { username: 'student', password: 'demo' }, {})
  writeSession(student)
  render(<MemoryRouter initialEntries={['/student/credit?entry=cle_demo_no_show&appeal=1#credit-ledger']}><CreditPage /></MemoryRouter>)
  expect(await screen.findByRole('combobox', { name: '申诉原因' })).toBeTruthy()
  expect(screen.getByRole('textbox', { name: '情况说明' })).toBeTruthy()
  const heading = await screen.findByRole('heading', { name: '未按时签到 · -5 分' })
  expect(heading.closest('article')?.getAttribute('data-highlighted')).toBe('true')
  expect(heading.closest('article')?.getAttribute('aria-current')).toBe('true')
})

test('深链可定位到第 3 页（page=2）的较旧计分记录并打开申诉表单', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  session()
  const entries = Array.from({ length: 45 }, (_, index) => ledgerEntry(index,
    index === 42 ? { id: 'cle_page_three_target', description: '较旧的扣分记录' } : {}))
  const fetcher = stubCreditApi(entries)
  render(<MemoryRouter initialEntries={['/student/credit?entry=cle_page_three_target&appeal=1#credit-ledger']}><CreditPage /></MemoryRouter>)
  expect(await screen.findByRole('combobox', { name: '申诉原因' })).toBeTruthy()
  const description = await screen.findByText('较旧的扣分记录')
  expect(description.closest('article')?.getAttribute('data-highlighted')).toBe('true')
  expect(description.closest('article')?.getAttribute('aria-current')).toBe('true')
  const ledgerUrls = ledgerRequestUrls(fetcher)
  expect(ledgerUrls).toContain('/api/v1/credit/ledger?page=1')
  expect(ledgerUrls).toContain('/api/v1/credit/ledger?page=2')
  expect(ledgerUrls.every((url) => !url.includes('size='))).toBe(true)
})

test('深链目标在所有计分记录中都不存在时展示明确的中文未找到提示', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  session()
  const fetcher = stubCreditApi(Array.from({ length: 25 }, (_, index) => ledgerEntry(index)))
  render(<MemoryRouter initialEntries={['/student/credit?entry=cle_missing&appeal=1#credit-ledger']}><CreditPage /></MemoryRouter>)
  const alert = await screen.findByRole('alert')
  expect(alert.textContent).toBe('未找到对应的计分记录，请从下方记录中选择需要申诉的项目。')
  expect(await screen.findByText('计分记录 0')).toBeTruthy()
  expect(screen.queryByRole('combobox', { name: '申诉原因' })).toBeNull()
  expect(document.querySelector('[data-highlighted="true"]')).toBeNull()
  const ledgerUrls = ledgerRequestUrls(fetcher)
  expect(ledgerUrls).toContain('/api/v1/credit/ledger?page=0')
  expect(ledgerUrls).toContain('/api/v1/credit/ledger?page=1')
  expect(ledgerUrls).not.toContain('/api/v1/credit/ledger?page=2')
})
