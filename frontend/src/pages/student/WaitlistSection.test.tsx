import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import type { components } from '../../api/schema'
import { clearSession, writeSession } from '../../auth/session'
import WaitlistSection from './WaitlistSection'

type Entry = components['schemas']['WaitlistEntry']
const offered: Entry = {
  id: 'wl_offer', zone: { id: 'zn_floor1', name: '一层综合区' },
  slot: { start: '2030-03-28T19:00:00+08:00', end: '2030-03-28T20:00:00+08:00' }, priority: 1,
  enqueued_at: '2030-03-28T18:00:00+08:00', status: 'OFFERED', expires_at: '2030-03-28T19:05:00+08:00',
}
const waiting: Entry = { ...offered, id: 'wl_wait', zone: { id: 'zn_floor2', name: '二层安静区' }, status: 'WAITING', expires_at: null }

function session() {
  writeSession({ access_token: 'waitlist-test', role: 'STUDENT', expires_at: new Date(Date.now() + 3_600_000).toISOString(), user: { id: 'student', display_name: '学生', credit_score: 100 } })
}

afterEach(() => { cleanup(); clearSession(); vi.unstubAllGlobals(); vi.useRealTimers() })

test('候补条目展示补位期限，确认补位按服务端结果刷新并提示下一步', async () => {
  session()
  let entries = [offered, waiting]
  const changes = vi.fn()
  const fetcher = vi.fn(async (url: string, init?: RequestInit) => {
    if (url.startsWith('/api/v1/waitlist') && (!init?.method || init.method === 'GET')) return Response.json({ items: entries, page: 0, size: 20, total: entries.length })
    if (url === '/api/v1/waitlist/wl_offer/confirm' && init?.method === 'POST') {
      expect(new Headers(init.headers).get('Idempotency-Key')).toBeTruthy()
      entries = entries.map((entry) => entry.id === 'wl_offer' ? { ...entry, status: 'CONFIRMED' as const } : entry)
      return Response.json({ id: 'bkg_from_waitlist' })
    }
    throw new Error(`unexpected ${init?.method} ${url}`)
  })
  vi.stubGlobal('fetch', fetcher)
  render(<MemoryRouter><WaitlistSection onBookingsChanged={changes} /></MemoryRouter>)
  expect(await screen.findByText('请在 2030-03-28 19:05 前确认，逾期将顺延下一位。')).toBeTruthy()
  expect(screen.getByText('共 2 条')).toBeTruthy()
  expect(screen.getByText('候补中')).toBeTruthy()
  fireEvent.click(screen.getByRole('button', { name: '确认补位' }))
  expect(await screen.findByText('补位已确认，请到“我的预约”完成签到。')).toBeTruthy()
  await waitFor(() => expect(screen.queryByRole('button', { name: '确认补位' })).toBeNull())
  expect(screen.getAllByText('已确认')).toHaveLength(1)
  expect(screen.getByText('候补中')).toBeTruthy()
  expect(changes).toHaveBeenCalledTimes(1)
})

test('退出候补失败时保留原状态并显示可读错误，不伪装成功', async () => {
  session()
  const fetcher = vi.fn(async (url: string, init?: RequestInit) => {
    if (url.startsWith('/api/v1/waitlist') && (!init?.method || init.method === 'GET')) return Response.json({ items: [waiting], page: 0, size: 20, total: 1 })
    if (url === '/api/v1/waitlist/wl_wait' && init?.method === 'DELETE') {
      return Response.json({ type: 'about:blank', title: '暂无法退出候补', status: 409, code: 'RULE_VIOLATION', detail: '候补状态已变化，请刷新后重试。', trace_id: 'wl-test' }, { status: 409, headers: { 'Content-Type': 'application/problem+json' } })
    }
    throw new Error(`unexpected ${url}`)
  })
  vi.stubGlobal('fetch', fetcher)
  render(<MemoryRouter><WaitlistSection onBookingsChanged={() => undefined} /></MemoryRouter>)
  fireEvent.click(await screen.findByRole('button', { name: '退出候补' }))
  expect(await screen.findByText('该操作不符合当前预约规则，请核对后重试。')).toBeTruthy()
  expect(screen.getByText('候补中')).toBeTruthy()
  expect(screen.queryByText('已取消')).toBeNull()
  expect(screen.getByRole('button', { name: '退出候补' })).toBeTruthy()
})
