import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import { apiPost } from '../../api/client'
import { mockFetch } from '../../api/weekTwoMock'
import { clearSession, writeSession } from '../../auth/session'
import OverviewPage from './OverviewPage'

afterEach(() => { cleanup(); clearSession(); vi.unstubAllEnvs(); vi.restoreAllMocks() })

test('三种报表按契约携带身份下载 CSV、使用安全文件名并回收 URL', async () => {
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const fetched = vi.fn(mockFetch)
  vi.stubGlobal('fetch', fetched)
  const session = await apiPost('/auth/login', { username: 'admin', password: 'demo' }, {})
  writeSession(session)
  const createObjectURL = vi.fn(() => 'blob:seatwise-test')
  const revokeObjectURL = vi.fn()
  vi.stubGlobal('URL', class extends URL { static createObjectURL = createObjectURL; static revokeObjectURL = revokeObjectURL })
  const names: string[] = []
  vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) { names.push(this.download) })
  render(<MemoryRouter><OverviewPage /></MemoryRouter>)
  await screen.findByRole('heading', { name: '有效利用率' })
  await screen.findByRole('heading', { name: '区域利用率差距' })
  expect(screen.getByText(/个百分点$/)).toBeTruthy()
  expect(screen.getAllByText(/有记录的日期：/)).toHaveLength(4)
  const select = screen.getByRole('combobox', { name: '报表类型' })
  for (const [key, label] of [['utilization', '利用率'], ['waste', '浪费'], ['violation', '违规分布']]) {
    fireEvent.change(select, { target: { value: key } })
    fireEvent.click(screen.getByRole('button', { name: '下载 CSV' }))
    await screen.findByText(`${label} CSV 已发起下载。`)
    const csv = fetched.mock.calls.find(([url]) => url === `/api/v1/admin/reports/${key}?group_by=day&format=csv`)
    expect(new Headers(csv?.[1]?.headers).get('Authorization')).toBe(`Bearer ${session.access_token}`)
    expect(new Headers(csv?.[1]?.headers).get('Accept')).toContain('text/csv')
  }
  expect(names).toEqual(['seatwise-utilization.csv', 'seatwise-waste.csv', 'seatwise-violation.csv'])
  expect(createObjectURL).toHaveBeenCalledTimes(3)
  await waitFor(() => expect(revokeObjectURL).toHaveBeenCalledTimes(3))
})
