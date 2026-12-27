import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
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

afterEach(() => { cleanup(); clearSession(); vi.restoreAllMocks(); vi.unstubAllGlobals(); vi.useRealTimers() })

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

test('读取后续分页，较早入队的待确认补位不会被前二十条历史遮住', async () => {
  session()
  const history = Array.from({ length: 20 }, (_, index): Entry => ({ ...waiting, id: `wl_old_${index}`, status: 'CANCELLED' }))
  const fetcher = vi.fn(async (url: string) => {
    const second = new URL(url, 'http://localhost').searchParams.get('page') === '1'
    return Response.json({ items: second ? [offered] : history, page: second ? 1 : 0, size: 20, total: 21 })
  })
  vi.stubGlobal('fetch', fetcher)
  render(<MemoryRouter><WaitlistSection onBookingsChanged={() => undefined} /></MemoryRouter>)
  expect(await screen.findByText('待确认补位')).toBeTruthy()
  expect(screen.getByText('共 21 条')).toBeTruthy()
  expect(fetcher).toHaveBeenCalledTimes(2)
})

function page(entries: Entry[]) {
  return Response.json({ items: entries, page: 0, size: 20, total: entries.length })
}

test('可见页轮询获位、过期和顺延结果，隐藏时暂停，恢复可见立即刷新', async () => {
  vi.useFakeTimers()
  session()
  const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible')
  let entries = [waiting]
  const fetcher = vi.fn(async () => page(entries))
  vi.stubGlobal('fetch', fetcher)
  await act(async () => { render(<MemoryRouter><WaitlistSection onBookingsChanged={() => undefined} /></MemoryRouter>) })
  expect(screen.getByText('候补中')).toBeTruthy()
  entries = [{ ...waiting, status: 'OFFERED', expires_at: offered.expires_at }]
  await act(() => vi.advanceTimersByTimeAsync(15_000))
  expect(screen.getByText('待确认补位')).toBeTruthy()
  expect(screen.getByText('请在 2030-03-28 19:05 前确认，逾期将顺延下一位。')).toBeTruthy()
  visibility.mockReturnValue('hidden')
  fireEvent(document, new Event('visibilitychange'))
  await act(() => vi.advanceTimersByTimeAsync(60_000))
  expect(fetcher).toHaveBeenCalledTimes(2)
  entries = [{ ...waiting, status: 'EXPIRED' }, offered]
  visibility.mockReturnValue('visible')
  await act(async () => { fireEvent(document, new Event('visibilitychange')) })
  expect(fetcher).toHaveBeenCalledTimes(3)
  expect(screen.getByText('已过期')).toBeTruthy()
  expect(screen.getByText('待确认补位')).toBeTruthy()
  expect(screen.getAllByRole('button', { name: '确认补位' })).toHaveLength(1)
})

test('隐藏和卸载中止请求，即使 fetch 忽略中止，迟到响应也不能覆盖新状态', async () => {
  vi.useFakeTimers()
  session()
  const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible')
  const signals: AbortSignal[] = []
  let stale!: (value: Response) => void
  const fetcher = vi.fn((_url: string, init: RequestInit) => {
    signals.push(init.signal as AbortSignal)
    return signals.length === 1 ? new Promise<Response>((resolve) => { stale = resolve }) : Promise.resolve(page([offered]))
  })
  vi.stubGlobal('fetch', fetcher)
  const view = render(<MemoryRouter><WaitlistSection onBookingsChanged={() => undefined} /></MemoryRouter>)
  visibility.mockReturnValue('hidden')
  fireEvent(document, new Event('visibilitychange'))
  expect(signals[0].aborted).toBe(true)
  visibility.mockReturnValue('visible')
  await act(async () => { fireEvent(document, new Event('visibilitychange')) })
  await act(async () => { stale(page([waiting])) })
  expect(screen.getByText('待确认补位')).toBeTruthy()
  expect(screen.queryByText('候补中')).toBeNull()
  view.unmount()
  expect(signals[1].aborted).toBe(true)
  await act(() => vi.advanceTimersByTimeAsync(60_000))
  fireEvent(document, new Event('visibilitychange'))
  expect(fetcher).toHaveBeenCalledTimes(2)
})

test('确认使在途查询失效，旧候补响应不能撤回已确认状态', async () => {
  vi.useFakeTimers()
  session()
  let reads = 0
  let stale!: (value: Response) => void
  let signal: AbortSignal | undefined
  vi.stubGlobal('fetch', vi.fn((_url: string, init: RequestInit) => {
    if (init.method === 'POST') return Promise.resolve(Response.json({ id: 'bkg_from_waitlist' }))
    reads++
    if (reads === 2) {
      signal = init.signal as AbortSignal
      return new Promise<Response>((resolve) => { stale = resolve })
    }
    return Promise.resolve(page([{ ...offered, status: reads > 2 ? 'CONFIRMED' : 'OFFERED' }]))
  }))
  await act(async () => { render(<MemoryRouter><WaitlistSection onBookingsChanged={() => undefined} /></MemoryRouter>) })
  await act(() => vi.advanceTimersByTimeAsync(15_000))
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: '确认补位' })) })
  expect(signal?.aborted).toBe(true)
  expect(screen.getByText('已确认')).toBeTruthy()
  await act(async () => { stale(page([offered])) })
  expect(screen.getByText('已确认')).toBeTruthy()
  expect(screen.queryByRole('button', { name: '确认补位' })).toBeNull()
})

test('确认遇到过期冲突也立即重读服务端状态', async () => {
  session()
  let expired = false
  vi.stubGlobal('fetch', async (_url: string, init: RequestInit) => {
    if (init.method === 'POST') {
      expired = true
      return Response.json({ title: '已过期', status: 409, code: 'BOOKING_STATE_CONFLICT' }, { status: 409 })
    }
    return page([{ ...offered, status: expired ? 'EXPIRED' : 'OFFERED' }])
  })
  render(<MemoryRouter><WaitlistSection onBookingsChanged={() => undefined} /></MemoryRouter>)
  fireEvent.click(await screen.findByRole('button', { name: '确认补位' }))
  expect(await screen.findByText('已过期')).toBeTruthy()
  expect(screen.queryByRole('button', { name: '确认补位' })).toBeNull()
})

test('初始隐藏不查询，轮询失败保留上次结果并可恢复', async () => {
  vi.useFakeTimers()
  session()
  const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('hidden')
  const fetcher = vi.fn().mockResolvedValueOnce(page([waiting])).mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce(page([offered]))
  vi.stubGlobal('fetch', fetcher)
  render(<MemoryRouter><WaitlistSection onBookingsChanged={() => undefined} /></MemoryRouter>)
  await act(() => vi.advanceTimersByTimeAsync(30_000))
  expect(fetcher).not.toHaveBeenCalled()
  visibility.mockReturnValue('visible')
  await act(async () => { fireEvent(document, new Event('visibilitychange')) })
  await act(() => vi.advanceTimersByTimeAsync(15_000))
  expect(screen.getByText('候补中')).toBeTruthy()
  expect(screen.getByText('以下为上次读取结果，候补状态可能已变化。')).toBeTruthy()
  await act(() => vi.advanceTimersByTimeAsync(15_000))
  expect(screen.getByText('待确认补位')).toBeTruthy()
  expect(screen.queryByText('以下为上次读取结果，候补状态可能已变化。')).toBeNull()
})
