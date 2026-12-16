import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, expect, test, vi } from 'vitest'
import SeatLayoutPicker from './SeatLayoutPicker'

const seats = [
  { id: 'st_1', label: 'A-01', status: 'AVAILABLE' as const },
  { id: 'st_2', label: 'A-02', status: 'CLOSED' as const },
  { id: 'st_3', label: 'A-03', status: 'AVAILABLE' as const },
]
afterEach(() => { cleanup(); vi.unstubAllGlobals(); vi.unstubAllEnvs() })

function setup(fail = false) {
  vi.stubEnv('DEV', false)
  const NativeURL = URL
  vi.stubGlobal('URL', class extends NativeURL {
    static createObjectURL = () => 'blob:student-map'
    static revokeObjectURL = vi.fn()
  })
  const select = vi.fn()
  vi.stubGlobal('fetch', vi.fn(async (url: string) => {
    if (url.endsWith('/layout')) return Response.json({ version: 2, image: { width: 400, height: 200, media_type: 'image/png' }, seats: [
      { ...seats[0], status: 'ACTIVE', x: 0.2, y: 0.3 }, { ...seats[1], status: 'DISABLED', x: 0.5, y: 0.3 }, { ...seats[2], status: 'ACTIVE' },
    ] })
    if (fail) return Response.json({ title: '更新冲突', code: 'LAYOUT_CONFLICT' }, { status: 409 })
    return new Response(new Uint8Array([1]), { headers: { 'Content-Type': 'image/png' } })
  }))
  render(<SeatLayoutPicker zoneId="east" seats={seats} selected="st_1" disabled={false} select={select} list={<p>完整列表可预约</p>} />)
  return { select }
}

test('默认平面图按 ID 合并时段状态，未定位保留可约，支持完整列表切换', async () => {
  const { select } = setup()
  await screen.findByRole('region', { name: '座位平面图' })
  fireEvent.click(screen.getByRole('button', { name: 'A-01 · 可约' }))
  expect(select).toHaveBeenLastCalledWith(seats[0])
  expect(screen.getByRole<HTMLButtonElement>('button', { name: 'A-02 · 暂不开放' }).disabled).toBe(true)
  fireEvent.click(screen.getByRole('button', { name: 'A-03 · 可约' }))
  expect(select).toHaveBeenLastCalledWith(seats[2])
  fireEvent.click(screen.getByRole('button', { name: '完整座位列表' }))
  expect(screen.getByText('完整列表可预约')).toBeTruthy()
  fireEvent.click(screen.getByRole('button', { name: '平面图' }))
  expect(screen.getByRole('region', { name: '座位平面图' })).toBeTruthy()
})

test('图片请求或解码失败均降级到原预约列表，不阻断预约', async () => {
  setup(true)
  await screen.findByText('平面图加载失败，仍可通过列表预约。')
  expect(screen.getByText('完整列表可预约')).toBeTruthy()
  cleanup()
  setup()
  fireEvent.error(await screen.findByAltText('区域平面图'))
  await screen.findByText('平面图加载失败，仍可通过列表预约。')
  expect(screen.getByText('完整列表可预约')).toBeTruthy()
})
