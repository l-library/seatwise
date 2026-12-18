import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import { apiGet, apiPost } from '../../api/client'
import { mockFetch } from '../../api/weekTwoMock'
import { clearSession, writeSession } from '../../auth/session'
import FacilitiesPage from './FacilitiesPage'

afterEach(() => { cleanup(); clearSession(); vi.unstubAllEnvs() })

test('mock 模式不在区域编辑和导入表单重复展示演示说明', async () => {
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'true')
  writeSession(await apiPost('/auth/login', { username: 'admin', password: 'demo' }, {}))
  render(<MemoryRouter><FacilitiesPage /></MemoryRouter>)
  fireEvent.click(await screen.findByRole('button', { name: '编辑 东区' }))
  expect(screen.queryByText(/演示专用|DEMO_OPEN|DEMO_CLOSED/)).toBeNull()
  fireEvent.click(screen.getByRole('button', { name: '关闭区域表单' }))
  fireEvent.click(screen.getByRole('button', { name: '维护 东区 座位' }))
  await screen.findByRole('heading', { name: '批量导入座位' })
  expect(screen.queryByText(/演示 CSV/)).toBeNull()
})

test('区域编辑不回填未知容量和状态，留空只发送原有字段，仍能独立停启座位', async () => {
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    const response = await mockFetch(url, init)
    if (url !== '/api/v1/zones' || (init?.method && init.method !== 'GET')) return response
    const body = await response.json() as { items: Record<string, unknown>[] }
    return Response.json({ ...body, items: body.items.map((item) => {
      const copy = { ...item }
      delete copy.capacity
      delete copy.status
      return copy
    }) })
  })
  vi.stubGlobal('fetch', fetcher)
  const session = await apiPost('/auth/login', { username: 'admin', password: 'demo' }, {})
  writeSession(session)
  render(<MemoryRouter><FacilitiesPage /></MemoryRouter>)
  fireEvent.click(await screen.findByRole('button', { name: '编辑 东区' }))
  expect(screen.getByRole<HTMLInputElement>('spinbutton', { name: '容量（座）' }).value).toBe('')
  expect(screen.getByRole<HTMLSelectElement>('combobox', { name: '区域状态' }).value).toBe('')
  expect(screen.getByText('当前容量保持不变，留空不修改。')).toBeTruthy()
  expect(screen.getByText('当前状态保持不变，留空不修改。关闭后暂停接收新预约。')).toBeTruthy()
  expect(screen.queryByText(/DEMO_OPEN|DEMO_CLOSED/)).toBeNull()
  fireEvent.change(screen.getByRole('textbox', { name: '区域名称' }), { target: { value: '东阅览区' } })
  fireEvent.change(screen.getByRole('textbox', { name: '维护理由' }), { target: { value: '统一标识' } })
  fireEvent.click(screen.getByRole('button', { name: '保存区域' }))
  await screen.findByText('东阅览区 已保存。')
  const patch = fetcher.mock.calls.find(([url]) => url === '/api/v1/admin/zones/zn_east')?.[1]
  expect(patch?.method).toBe('PATCH')
  expect(JSON.parse(String(patch?.body))).toEqual({ name: '东阅览区', open_from: '08:00', open_to: '22:00', reason: '统一标识' })
  fireEvent.click(await screen.findByRole('button', { name: '维护 东阅览区 座位' }))
  fireEvent.click(await screen.findByRole('button', { name: '停用 E-01' }))
  fireEvent.change(screen.getByRole('textbox', { name: 'E-01 启停理由' }), { target: { value: '座椅维修' } })
  fireEvent.click(screen.getByRole('button', { name: '保存座位状态' }))
  await screen.findByRole('button', { name: '启用 E-01' })
  const managed = await apiGet('/admin/zones/{zone_id}/seats', { token: session.access_token, pathParams: { zone_id: 'zn_east' } })
  expect(managed.items.find((seat) => seat.id === 'seat_e1')?.status).toBe('DISABLED')
})

test('显式更新区域容量及后端状态编码，无效容量不发送，后端拒绝理由原样展示', async () => {
  vi.stubEnv('DEV', false)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'true')
  let rejectNext = true
  const updateZone = vi.fn((_init: RequestInit) => {
    if (rejectNext) {
      rejectNext = false
      return Response.json({
        type: 'https://seatwise.local/problems/validation', title: '状态校验失败', status: 400,
        code: 'VALIDATION_FAILED', detail: '区域状态暂不可用。', trace_id: 'invalid-zone-status',
      }, { status: 400, headers: { 'Content-Type': 'application/problem+json' } })
    }
    return Response.json({ id: 'zn_north', name: '北区', open_from: '09:00', open_to: '20:00', seat_total: 1, seat_available: 1 })
  })
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => url === '/api/v1/admin/zones/zn_north' ? updateZone(init) : mockFetch(url, init))
  const session = await apiPost('/auth/login', { username: 'admin', password: 'demo' }, {})
  writeSession(session)
  render(<MemoryRouter><FacilitiesPage /></MemoryRouter>)
  fireEvent.click(await screen.findByRole('button', { name: '编辑 北区' }))
  expect(screen.queryByText(/DEMO_OPEN|DEMO_CLOSED/)).toBeNull()
  const capacity = screen.getByRole('spinbutton', { name: '容量（座）' })
  const status = screen.getByRole('combobox', { name: '区域状态' })
  const save = screen.getByRole('button', { name: '保存区域' })
  fireEvent.change(screen.getByRole('textbox', { name: '维护理由' }), { target: { value: '调整区域' } })
  fireEvent.change(capacity, { target: { value: '1.5' } })
  fireEvent.submit(save.closest('form')!)
  expect((await screen.findByRole('alert')).textContent).toBe('容量须为正整数。')
  expect(updateZone).not.toHaveBeenCalled()
  fireEvent.change(capacity, { target: { value: '6' } })
  fireEvent.change(status, { target: { value: 'CLOSED' } })
  fireEvent.click(save)
  await screen.findByText('区域状态暂不可用。')
  fireEvent.click(save)
  await screen.findByText('北区 已保存。')
  expect(updateZone).toHaveBeenCalledTimes(2)
  const [patch] = updateZone.mock.calls[1]
  expect(patch.method).toBe('PATCH')
  expect(JSON.parse(String(patch.body))).toEqual({
    name: '北区', open_from: '09:00', open_to: '20:00', reason: '调整区域', capacity: 6, status: 'CLOSED',
  })
  expect(new Headers(patch.headers).get('Authorization')).toBe(`Bearer ${session.access_token}`)
  expect(new Headers(patch.headers).get('Idempotency-Key')).toBeTruthy()
})

test('区域容量约束 CSV 导入，逐行展示结果，临时闭馆使用北京时间', async () => {
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const fetcher = vi.fn(mockFetch)
  vi.stubGlobal('fetch', fetcher)
  const session = await apiPost('/auth/login', { username: 'admin', password: 'demo' }, {})
  writeSession(session)
  render(<MemoryRouter><FacilitiesPage /></MemoryRouter>)
  fireEvent.click(screen.getByRole('button', { name: '新增区域' }))
  fireEvent.change(screen.getByLabelText('区域名称'), { target: { value: '研习室' } })
  fireEvent.change(screen.getByLabelText('容量（座）'), { target: { value: '1' } })
  fireEvent.change(screen.getByLabelText('开放起点'), { target: { value: '08:00' } })
  fireEvent.change(screen.getByLabelText('开放终点'), { target: { value: '18:00' } })
  fireEvent.change(screen.getByLabelText('维护理由'), { target: { value: '新设' } })
  fireEvent.click(screen.getByRole('button', { name: '保存区域' }))
  fireEvent.click(await screen.findByRole('button', { name: '维护 研习室 座位' }))
  fireEvent.change(screen.getByLabelText('座位 CSV 文件'), { target: { files: [new File(['\ufefflabel\r\n"S,01"\r\n"S,01"\r\nS-02\r\n'], 'seats.csv', { type: 'text/csv' })] } })
  fireEvent.change(screen.getByLabelText('导入理由'), { target: { value: '新学期扩容' } })
  fireEvent.submit(screen.getByRole('button', { name: '导入 CSV' }).closest('form')!)
  await screen.findByText('已导入 1 条，跳过 2 条。')
  expect(screen.getByText('第 3 行：重复座位号。')).toBeTruthy()
  expect(screen.getByText('第 4 行：已达到区域容量。')).toBeTruthy()
  await screen.findByRole('button', { name: '停用 S,01' })
  const upload = fetcher.mock.calls.find(([url]) => url.endsWith('/seats/import'))?.[1]
  expect(upload?.body).toBeInstanceOf(FormData)
  expect(new Headers(upload?.headers).get('Content-Type')).toBeNull()
  expect(new Headers(upload?.headers).get('Authorization')).toBe(`Bearer ${session.access_token}`)
  fireEvent.click(await screen.findByRole('button', { name: '临时关闭 研习室' }))
  fireEvent.change(screen.getByLabelText('闭馆开始'), { target: { value: '2030-03-22T10:30' } })
  fireEvent.change(screen.getByLabelText('闭馆结束'), { target: { value: '2030-03-22T12:00' } })
  fireEvent.change(screen.getByLabelText('闭馆理由'), { target: { value: '临时检修' } })
  fireEvent.click(screen.getByRole('button', { name: '保存临时闭馆' }))
  await screen.findByText(/闭馆已保存.*临时检修/)
  const closure = fetcher.mock.calls.find(([url]) => url.endsWith('/closures'))?.[1]
  expect(JSON.parse(String(closure?.body))).toEqual({ from: '2030-03-22T10:30:00+08:00', to: '2030-03-22T12:00:00+08:00', reason: '临时检修' })
})
