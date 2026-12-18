import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { createMemoryRouter, RouterProvider } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import { apiPost } from '../../api/client'
import { mockFetch } from '../../api/weekTwoMock'
import { routes } from '../../app/router'
import { clearSession, writeSession } from '../../auth/session'

afterEach(() => { cleanup(); clearSession(); vi.unstubAllEnvs(); vi.unstubAllGlobals(); vi.useRealTimers() })
async function openStudent(fetcher: typeof mockFetch, date = '2040-03-18') {
  vi.setSystemTime(new Date(`${date}T09:50:00+08:00`))
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  vi.stubGlobal('fetch', fetcher)
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  render(<RouterProvider router={createMemoryRouter(routes, { initialEntries: ['/student'] })} />)
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  fireEvent.click(find)
  await screen.findByRole('button', { name: 'E-01，可预约' })
}

test('建议可忽略和关闭；接受会清除旧座位和失败写键，重查真实座位而不自动预约', async () => {
  const keys: string[] = []
  const fetcher = vi.fn(async (url: string, init: RequestInit = {}) => {
    if (url === '/api/v1/bookings' && init.method === 'POST') {
      keys.push(new Headers(init.headers).get('Idempotency-Key')!)
      if (keys.length === 1) throw new Error('断网')
    }
    return mockFetch(url, init)
  })
  await openStudent(fetcher)
  await screen.findByRole('button', { name: '接受建议：北区' })
  const panel = within(screen.getByRole('heading', { name: '找座参考' }).closest('section')!)
  expect(panel.getByText('56%')).toBeTruthy()
  const suggestions = within(panel.getByRole('heading', { name: '错峰／换区建议' }).closest('section')!)
  expect(suggestions.queryByText('78%')).toBeNull()
  expect(suggestions.getByText('步行约 6 分钟')).toBeTruthy()
  fireEvent.click(suggestions.getByRole('button', { name: '忽略建议：北区' }))
  expect(panel.queryByRole('button', { name: '接受建议：北区' })).toBeNull()
  fireEvent.click(panel.getByRole('button', { name: '关闭建议' }))
  expect(panel.queryByRole('heading', { name: '错峰／换区建议' })).toBeNull()
  fireEvent.click(panel.getByRole('button', { name: '显示建议' }))
  fireEvent.click(panel.getByRole('button', { name: '重新读取预测' }))
  await screen.findByRole('button', { name: '接受建议：北区' })
  fireEvent.click(screen.getByRole('button', { name: 'E-01，可预约' }))
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  await screen.findByRole('alert')
  fireEvent.click(screen.getByRole('button', { name: '接受建议：北区' }))
  await screen.findByRole('button', { name: 'N-01，可预约' })
  expect(screen.queryByRole('heading', { name: '确认预约信息' })).toBeNull()
  expect(screen.queryByRole('alert')).toBeNull()
  expect(screen.getByRole<HTMLSelectElement>('combobox', { name: '区域' }).value).toBe('zn_north')
  expect(keys).toHaveLength(1)
  expect(fetcher.mock.calls.some(([url]) => url.startsWith('/api/v1/zones/zn_north/seats?'))).toBe(true)
  fireEvent.click(screen.getByRole('button', { name: 'N-01，可预约' }))
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  await screen.findByRole('heading', { name: '预约已提交' })
  expect(keys).toHaveLength(2)
  expect(keys[1]).not.toBe(keys[0])
})

test.each(['offline', 'disabled', 'coverage', 'malformed', 'timeout'] as const)('预测 %s 时仍能用三步预约，不用预测数字装饰座位', async (failure) => {
  const fetcher = async (url: string, init: RequestInit = {}) => {
    if (url.includes('/find-seat-probability?')) {
      if (failure === 'offline') throw new Error('offline')
      if (failure === 'timeout') throw new DOMException('TimeoutError', 'TimeoutError')
      const response = await mockFetch(url, init)
      const data = await response.json()
      return Response.json({ ...data, ...(failure === 'disabled' ? { available: false, insufficient_reason: 'PREDICTION_DISABLED' }
        : failure === 'coverage' ? { coverage: 0.89 } : { model_version: '' }) })
    }
    return mockFetch(url, init)
  }
  await openStudent(fetcher, { offline: '2041-03-18', disabled: '2041-03-19', coverage: '2041-03-20', malformed: '2041-03-21', timeout: '2041-03-22' }[failure])
  await screen.findByText({ disabled: '预测已关闭', coverage: '暂无预测', malformed: '暂无预测', timeout: '暂无预测', offline: '暂无预测' }[failure])
  expect(screen.queryByText('56%')).toBeNull()
  expect(screen.queryByRole('button', { name: /接受建议/ })).toBeNull()
  const seats = screen.getByRole('list', { name: '座位列表' })
  expect(seats.textContent).not.toMatch(/%|估算/)
  fireEvent.click(screen.getByRole('button', { name: 'E-01，可预约' }))
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  await screen.findByRole('heading', { name: '预约已提交' })
})

test('未来两小时逐点查询 D2，D1 仅显示独立占用分档，不把 probability 当成功率', async () => {
  const fetcher = vi.fn(async (url: string, init: RequestInit = {}) => {
    const response = await mockFetch(url, init)
    if (url.includes('/occupancy-timeline?')) {
      const data = await response.json()
      return Response.json({ ...data, series: data.series.map((item: object) => ({ ...item, probability: 0.999 })) })
    }
    return response
  })
  await openStudent(fetcher)
  await screen.findByText('56%')
  fireEvent.click(screen.getByText('查看随后两小时找座预测'))
  await screen.findByRole('heading', { name: /12:00.*到达/ })
  expect(fetcher.mock.calls.filter(([url]) => url.includes('/find-seat-probability?'))).toHaveLength(5)
  fireEvent.click(screen.getByText('查看区域占用趋势'))
  await screen.findAllByText('占用高')
  const trendItem = screen.getAllByRole('listitem').find((item) => item.textContent?.includes('10:00') && item.textContent.includes('占用高'))!
  expect(trendItem).toBeTruthy()
  expect(within(trendItem).getByText(/10:00/)).toBeTruthy()
  const occupancy = screen.getByText('估算占用').closest('p')!
  expect(within(occupancy).getByText('东区')).toBeTruthy()
  expect(screen.queryByText(/不代表单个座位/)).toBeNull()
  expect(screen.queryByText('100%')).toBeNull()
  expect(screen.queryByText('99.9%')).toBeNull()
  fireEvent.click(screen.getByText('查看更可能有座的区域排序'))
  await screen.findByRole('heading', { name: /第 1 位.*北区/ })
  const order = within(screen.getByRole('list', { name: '区域找座概率排序' })).getAllByRole('listitem')
  expect(order[0].textContent).toContain('78%')
  expect(order[1].textContent).toContain('56%')
})

test('换条件取消旧请求，迟到的预测和建议不能回填新条件', async () => {
  let resolve!: (response: Response) => void
  let signal: AbortSignal | undefined | null
  const old = new Promise<Response>((done) => { resolve = done })
  const fetcher = async (url: string, init: RequestInit = {}) => {
    if (url.includes('/find-seat-probability?') && new URL(url, 'https://demo').searchParams.get('slot_start')?.includes('10:00:00')) {
      signal = init.signal
      return old
    }
    return mockFetch(url, init)
  }
  await openStudent(fetcher)
  fireEvent.change(screen.getByRole('combobox', { name: '开始时间' }), { target: { value: '11:00' } })
  expect(signal?.aborted).toBe(true)
  expect(screen.queryByRole('heading', { name: '找座参考' })).toBeNull()
  await act(async () => { resolve(Response.json({ probability: 0.999 })); await old })
  expect(screen.queryByText(/99.9%|100%/)).toBeNull()
  fireEvent.click(screen.getByRole('button', { name: '查看座位' }))
  await screen.findByText('56%')
  const cardSlot = (await screen.findAllByText('11:00–12:00')).map((text) => text.closest('p')).find((row) => row?.textContent?.includes('东区'))!
  expect(cardSlot).toBeTruthy()
})


test('一周入口按需加载；浏览日期不修改预约条件或触发预约', async () => {
  const fetcher = vi.fn(mockFetch)
  await openStudent(fetcher, '2043-03-18')
  await screen.findByText('56%')
  expect(fetcher.mock.calls.some(([url]) => url.includes('/long-horizon-forecast?'))).toBe(false)
  fireEvent.click(screen.getByText('查看一周找座预测'))
  fireEvent.click(await screen.findByRole('button', { name: '第 5 天 2025-06-07' }))
  expect(screen.getByRole('heading', { name: '2025-06-07 10:00' })).toBeTruthy()
  expect(screen.getByRole<HTMLSelectElement>('combobox', { name: '区域' }).value).toBe('zn_east')
  expect(fetcher.mock.calls.filter(([url]) => url.includes('/long-horizon-forecast?'))).toHaveLength(1)
  expect(fetcher.mock.calls.some(([url, init]) => url === '/api/v1/bookings' && init?.method === 'POST')).toBe(false)
  expect(screen.getByText('查看随后两小时找座预测')).toBeTruthy()
})
