import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { createMemoryRouter, RouterProvider } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import type { components } from '../../api/schema'
import { clearSession, writeSession } from '../../auth/session'
import SeatLayoutPage from './SeatLayoutPage'

type Layout = components['schemas']['SeatLayout']
const initial: Layout = { version: 3, image: { width: 400, height: 200, media_type: 'image/png' }, seats: [
  { id: 'st_81', label: 'A-01', status: 'ACTIVE', x: 0.25, y: 0.5 },
  { id: 'st_82', label: 'A-02', status: 'DISABLED' },
] }

afterEach(() => { cleanup(); clearSession(); vi.restoreAllMocks(); vi.unstubAllGlobals(); vi.unstubAllEnvs() })

function setup(save?: (init: RequestInit) => Response | Promise<Response>) {
  vi.stubEnv('DEV', false)
  writeSession({ access_token: 'admin-token', role: 'ADMIN', expires_at: new Date(Date.now() + 3_600_000).toISOString(),
    user: { id: 'admin', display_name: '管理员', credit_score: 100 } })
  const NativeURL = URL
  let sequence = 0
  vi.stubGlobal('URL', class extends NativeURL {
    static createObjectURL = vi.fn(() => `blob:layout-${sequence++}`)
    static revokeObjectURL = vi.fn()
  })
  const writes = vi.fn(async (init: RequestInit) => save ? save(init) : Response.json({ ...initial, version: 4 }))
  vi.stubGlobal('fetch', vi.fn(async (url: string, init: RequestInit) => {
    if (url === '/api/v1/zones') return Response.json({ items: [{ id: 'east', name: '东区', seat_total: 2, seat_available: 1, capacity: 1 }] })
    if (url === '/api/v1/zones/east/layout') return Response.json(initial)
    if (url.startsWith('/api/v1/zones/east/layout/image')) return new Response(new Uint8Array([1]), { headers: { 'Content-Type': 'image/png' } })
    if (url === '/api/v1/admin/zones/east/layout') return writes(init)
    throw new Error(`Unexpected request: ${url}`)
  }))
  const router = createMemoryRouter([
    { path: '/admin/facilities/:zoneId/layout', Component: SeatLayoutPage },
    { path: '/admin/facilities', element: <h1>区域维护</h1> },
  ], { initialEntries: ['/admin/facilities/east/layout'] })
  render(<RouterProvider router={router} />)
  return { writes, router }
}

async function editFirst() {
  fireEvent.click(await screen.findByRole('button', { name: '编辑布局' }))
  fireEvent.change(screen.getByRole('combobox', { name: '选择维护座位' }), { target: { value: 'st_81' } })
}

test('浏览不写入；改名/移除标点可撤销重做；失败保留草稿并使用同一幂等键重试', async () => {
  let first = true
  const { writes } = setup(async (init) => {
    if (first) {
      first = false
      return Response.json({ type: 'https://seatwise.local/problems/layout', trace_id: 'conflict-test', title: '布局已被修改', code: 'LAYOUT_CONFLICT', detail: '其他管理员已保存。' }, { status: 409, headers: { 'Content-Type': 'application/problem+json' } })
    }
    const request = JSON.parse(String((init.body as FormData).get('layout'))) as components['schemas']['SeatLayoutSaveRequest']
    return Response.json({ ...initial, version: 4, seats: request.seats.map((seat) => ({ ...seat, status: seat.id === 'st_82' ? 'DISABLED' : 'ACTIVE' })) })
  })
  await editFirst()
  expect(writes).not.toHaveBeenCalled()
  fireEvent.change(screen.getByRole('textbox', { name: '座位名称' }), { target: { value: '阅览-01' } })
  fireEvent.click(screen.getByRole('button', { name: '撤销' }))
  expect(screen.getByRole<HTMLInputElement>('textbox', { name: '座位名称' }).value).toBe('A-01')
  fireEvent.click(screen.getByRole('button', { name: '重做' }))
  fireEvent.click(screen.getByRole('button', { name: '移除标点（保留座位）' }))
  expect(screen.getByRole<HTMLInputElement>('spinbutton', { name: '水平位置（%）' }).value).toBe('')
  fireEvent.click(screen.getByRole('button', { name: '撤销' }))
  expect(screen.getByRole<HTMLInputElement>('spinbutton', { name: '水平位置（%）' }).value).toBe('25')
  expect(screen.queryByRole('button', { name: '删除未保存的新座位' })).toBeNull()
  fireEvent.change(screen.getByRole('textbox', { name: '布局维护理由' }), { target: { value: '现场标识调整' } })
  fireEvent.click(screen.getByRole('button', { name: '保存布局' }))
  await screen.findByText('其他管理员已保存。')
  expect(screen.getByRole<HTMLInputElement>('textbox', { name: '座位名称' }).value).toBe('阅览-01')
  fireEvent.click(screen.getByRole('button', { name: '保存布局' }))
  await screen.findByText('布局已整批保存，学生端重新查询即可使用。')
  expect(writes).toHaveBeenCalledTimes(2)
  const firstRequest = writes.mock.calls[0][0], secondRequest = writes.mock.calls[1][0]
  expect(new Headers(firstRequest.headers).get('Idempotency-Key')).toBe(new Headers(secondRequest.headers).get('Idempotency-Key'))
  expect((firstRequest.body as FormData).get('layout')).toBe((secondRequest.body as FormData).get('layout'))
  expect(JSON.parse(String((secondRequest.body as FormData).get('layout')))).toEqual({ version: 3, reason: '现场标识调整', seats: [
    { id: 'st_81', label: '阅览-01', x: 0.25, y: 0.5 }, { id: 'st_82', label: 'A-02' },
  ] })
  expect(new Headers(firstRequest.headers).get('Authorization')).toBe('Bearer admin-token')
  expect(new Headers(firstRequest.headers).get('Content-Type')).toBeNull()
})

test('底图替换只预览、可撤销重做、保留坐标；放弃后不上传', async () => {
  const { writes } = setup()
  vi.stubGlobal('Image', class { naturalWidth = 800; naturalHeight = 400; src = ''; decode() { return Promise.resolve() } })
  await editFirst()
  await screen.findByAltText('区域平面图')
  const old = screen.getByAltText<HTMLImageElement>('区域平面图').src
  const file = new File(['new-image'], 'new.webp', { type: 'image/webp' })
  fireEvent.change(screen.getByLabelText('上传或替换平面图'), { target: { files: [file] } })
  await screen.findByText('底图仅为预览；原标点保留相对位置，请逐一核对后保存。')
  await waitFor(() => expect(screen.getByAltText<HTMLImageElement>('区域平面图').src).not.toBe(old))
  expect(screen.getByRole<HTMLInputElement>('spinbutton', { name: '水平位置（%）' }).value).toBe('25')
  fireEvent.click(screen.getByRole('button', { name: '撤销' }))
  expect(screen.getByAltText<HTMLImageElement>('区域平面图').src).toBe(old)
  fireEvent.click(screen.getByRole('button', { name: '重做' }))
  await waitFor(() => expect(screen.getByAltText<HTMLImageElement>('区域平面图').src).not.toBe(old))
  vi.spyOn(window, 'confirm').mockReturnValue(true)
  fireEvent.click(screen.getByRole('button', { name: '放弃编辑' }))
  await screen.findByRole('button', { name: '编辑布局' })
  expect(screen.getByAltText<HTMLImageElement>('区域平面图').src).toBe(old)
  expect(writes).not.toHaveBeenCalled()
  expect(URL.revokeObjectURL).toHaveBeenCalled()
})

test('重名和超限图片不提交；未定位已有座位可用数值定位', async () => {
  const { writes } = setup()
  await editFirst()
  fireEvent.change(screen.getByRole('textbox', { name: '座位名称' }), { target: { value: 'a-02' } })
  fireEvent.change(screen.getByRole('textbox', { name: '布局维护理由' }), { target: { value: '调整' } })
  fireEvent.click(screen.getByRole('button', { name: '保存布局' }))
  await screen.findByText('座位名称须为 1–32 字符且本区域内唯一。')
  expect(writes).not.toHaveBeenCalled()
  fireEvent.change(screen.getByLabelText('上传或替换平面图'), { target: { files: [new File(['x'], 'x.svg', { type: 'image/svg+xml' })] } })
  await screen.findByText('请选择 PNG、JPEG 或 WebP 图片，不能为空且不得超过 10 MiB。')
  fireEvent.change(screen.getByRole('combobox', { name: '选择维护座位' }), { target: { value: 'st_82' } })
  fireEvent.change(screen.getByRole('spinbutton', { name: '水平位置（%）' }), { target: { value: '40' } })
  expect(screen.getByRole<HTMLInputElement>('spinbutton', { name: '垂直位置（%）' }).value).toBe('50')
  expect(writes).not.toHaveBeenCalled()
})
