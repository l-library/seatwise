import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, expect, test, vi } from 'vitest'
import { apiPost } from '../../api/client'
import { mockFetch } from '../../api/weekTwoMock'
import { clearSession, writeSession } from '../../auth/session'
import LongHorizonForecast from './LongHorizonForecast'

const endpoint = '/api/v1/zones/zn_east/long-horizon-forecast?days=7&granularity=hour'
afterEach(() => { cleanup(); clearSession(); vi.unstubAllEnvs(); vi.unstubAllGlobals(); vi.useRealTimers() })
async function login(fetcher: typeof mockFetch = mockFetch) {
  vi.setSystemTime(new Date('2040-03-18T09:50:00+08:00'))
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  vi.stubGlobal('fetch', fetcher)
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
}

test('整包读取七天，按响应日期切到第五天十点；不改变锚点或重复请求', async () => {
  const fetcher = vi.fn(mockFetch)
  await login(fetcher)
  render(<LongHorizonForecast zoneId="zn_east" />)
  await screen.findByRole('button', { name: '第 5 天 2040-03-22' })
  fireEvent.click(screen.getByRole('button', { name: '第 5 天 2040-03-22' }))
  fireEvent.click(screen.getByRole('button', { name: '10:00 预计占用 60% 找座概率 66% 占用 P90 75%' }))
  const selected = within(screen.getByRole('region', { name: '选中时刻预测' }))
  expect(selected.getByRole('heading', { name: '2040-03-22 10:00' })).toBeTruthy()
  expect(screen.getByText('基于截至 2040-03-17 的历史数据')).toBeTruthy()
  expect(selected.getByText('66%')).toBeTruthy()
  expect(selected.getByText('60%')).toBeTruthy()
  expect(selected.getByText('75%')).toBeTruthy()
  expect(selected.getByText('占用 P90')).toBeTruthy()
  expect(fetcher.mock.calls.filter(([url]) => url.includes('/long-horizon-forecast?')).map(([url]) => url)).toEqual([endpoint])
  const details = screen.getByText('数据详情').closest('details')!
  expect(details.open).toBe(false)
  expect(details.textContent).toContain('指标口径：代理指标')
  expect(screen.getByRole('region', { name: '一周找座预测' }).textContent).not.toMatch(/模拟数据|估算|演示|不代表|不说明/)
})

test('概率同为 100% 时仍突出不同占用，条形使用 P50，概率与 P90 保留', async () => {
  await login(async (url, init) => {
    const response = await mockFetch(url, init)
    if (!url.includes('/long-horizon-forecast?')) return response
    const data = await response.json()
    return Response.json({ ...data, series: data.series.map((point: { hour: number }) => ({
      ...point, find_seat_probability: 1, band: 'HIGH',
      ...(point.hour === 0 ? { p50: 0.10, p90: 0.25 } : point.hour === 12 ? { p50: 0.85, p90: 0.98 } : {}),
    })) })
  })
  render(<LongHorizonForecast zoneId="zn_east" />)
  const quiet = await screen.findByRole('button', { name: '00:00 预计占用 10% 找座概率 100% 占用 P90 25%' })
  const busy = screen.getByRole('button', { name: '12:00 预计占用 85% 找座概率 100% 占用 P90 98%' })
  expect(within(quiet).getByText('10%').className).toContain('text-brand')
  expect(within(busy).getByText('85%').className).toContain('text-brand')
  expect(within(busy).getByText('找座概率 100%').className).toContain('sw-muted')
  expect(quiet.querySelector<HTMLElement>('[aria-hidden="true"] > span')?.style.width).toBe('10%')
  expect(busy.querySelector<HTMLElement>('[aria-hidden="true"] > span')?.style.width).toBe('85%')
  fireEvent.click(busy)
  const selected = within(screen.getByRole('region', { name: '选中时刻预测' }))
  expect(selected.getAllByRole('term').map((term) => term.textContent)).toEqual(['预计占用（P50）', '找座概率', '占用 P90'])
  expect(selected.getByText('85%').className).toContain('text-3xl')
  expect(selected.getByText('100%').className).not.toContain('text-brand')
  expect(selected.getByText('98%')).toBeTruthy()
  expect(selected.getByText('找座机会：较多')).toBeTruthy()
})

test('缺失小时显示暂无数据，零概率仍显示为零', async () => {
  await login(async (url, init) => {
    const response = await mockFetch(url, init)
    if (!url.includes('/long-horizon-forecast?')) return response
    const data = await response.json()
    return Response.json({ ...data, series: data.series.filter((point: { hour: number }) => point.hour !== 10)
      .map((point: { hour: number }) => point.hour === 11 ? { ...point, find_seat_probability: 0 } : point) })
  })
  render(<LongHorizonForecast zoneId="zn_east" />)
  await screen.findByRole('button', { name: '10:00 暂无数据' })
  expect(within(screen.getByRole('region', { name: '选中时刻预测' })).getByText('暂无数据')).toBeTruthy()
  fireEvent.click(screen.getByRole('button', { name: '11:00 预计占用 56% 找座概率 0% 占用 P90 71%' }))
  expect(within(screen.getByRole('region', { name: '选中时刻预测' })).getByText('0%')).toBeTruthy()
})

test.each(['unavailable', 'coverage', 'malformed', 'offline', 'timeout'] as const)('%s 时隐藏所有数字；重试可恢复', async (failure) => {
  let fail = true
  await login(async (url, init) => {
    if (fail && url.includes('/long-horizon-forecast?')) {
      if (failure === 'offline') throw new Error('offline')
      if (failure === 'timeout') throw new DOMException('TimeoutError', 'TimeoutError')
      const data = await (await mockFetch(url, init)).json()
      return Response.json({ ...data, ...(failure === 'unavailable' ? { available: false, insufficient_reason: 'MODEL_UNAVAILABLE' }
        : failure === 'coverage' ? { coverage: 0.89 } : { find_seat_model_version: '' }) })
    }
    return mockFetch(url, init)
  })
  render(<LongHorizonForecast zoneId="zn_east" />)
  await screen.findByText(failure === 'unavailable' ? '一周预测暂不可用' : failure === 'offline' || failure === 'timeout' ? '一周预测读取失败，请重试。' : '一周预测数据暂不可用')
  expect(screen.queryByText(/%/)).toBeNull()
  expect(screen.queryByRole('group', { name: '预测日期' })).toBeNull()
  expect(screen.queryByText('占用模型：demo-zone-7d-v1')).toBeNull()
  fail = false
  fireEvent.click(screen.getByRole('button', { name: '重新读取一周预测' }))
  await screen.findByRole('button', { name: '第 1 天 2040-03-18' })
})

test('切换区域立即隐藏旧数据并取消旧请求；迟到响应不能覆盖新区域', async () => {
  let resolve!: (response: Response) => void
  let oldSignal: AbortSignal | null | undefined
  let oldResponse: Response | undefined
  const pending = new Promise<Response>((done) => { resolve = done })
  await login(async (url, init = {}) => {
    if (url === endpoint) { oldSignal = init.signal; oldResponse = await mockFetch(url, init); return pending }
    return mockFetch(url, init)
  })
  const view = render(<LongHorizonForecast zoneId="zn_east" />)
  await waitFor(() => expect(oldResponse).toBeTruthy())
  expect(screen.getByRole('status').textContent).toContain('正在读取')
  view.rerender(<LongHorizonForecast zoneId="zn_north" />)
  expect(oldSignal?.aborted).toBe(true)
  await screen.findByText('北区')
  await act(async () => { resolve(oldResponse!); await pending })
  expect(screen.queryByText('东区')).toBeNull()
  expect(screen.getByText('北区')).toBeTruthy()
})
