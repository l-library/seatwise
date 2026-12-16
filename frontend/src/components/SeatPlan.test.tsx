import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, expect, test, vi } from 'vitest'
import SeatPlan from './SeatPlan'

class TestPointerEvent extends MouseEvent {
  pointerId: number
  pointerType: string
  constructor(name: string, init: PointerEventInit) {
    super(name, init)
    this.pointerId = init.pointerId ?? 0
    this.pointerType = init.pointerType ?? 'touch'
  }
}

afterEach(() => { cleanup(); vi.restoreAllMocks(); vi.unstubAllGlobals() })

function plan() {
  vi.stubGlobal('PointerEvent', TestPointerEvent)
  const select = vi.fn(), place = vi.fn(), move = vi.fn()
  render(<SeatPlan src="blob:plan" width={400} height={200} editing seats={[{ id: 'st_1', label: 'A-01', status: 'ACTIVE', x: 0.25, y: 0.5 }]}
    onSelect={select} onPlace={place} onMove={move} />)
  const viewport = screen.getByRole('region', { name: '座位平面图' })
  const plane = screen.getByAltText('区域平面图').parentElement!
  vi.spyOn(viewport, 'getBoundingClientRect').mockReturnValue({ left: 0, top: 0, width: 800, height: 480 } as DOMRect)
  vi.spyOn(plane, 'getBoundingClientRect').mockReturnValue({ left: 0, top: 40, right: 800, bottom: 440, width: 800, height: 400 } as DOMRect)
  return { viewport, select, place, move, seat: screen.getByRole('button', { name: 'A-01 · 启用' }) }
}

test('点击空白生成归一化坐标，平移不误增座位', () => {
  const { viewport, place } = plan()
  fireEvent.pointerDown(viewport, { pointerId: 1, clientX: 400, clientY: 240 })
  fireEvent.pointerUp(viewport, { pointerId: 1, clientX: 400, clientY: 240 })
  expect(place).toHaveBeenCalledExactlyOnceWith({ x: 0.5, y: 0.5 })
  place.mockClear()
  fireEvent.pointerDown(viewport, { pointerId: 2, clientX: 400, clientY: 240 })
  fireEvent.pointerMove(viewport, { pointerId: 2, clientX: 500, clientY: 240 })
  fireEvent.pointerUp(viewport, { pointerId: 2, clientX: 500, clientY: 240 })
  expect(place).not.toHaveBeenCalled()
})

test('单指拖点只在结束时提交一次，取消不提交；键盘可微调', () => {
  const { viewport, seat, move } = plan()
  fireEvent.pointerDown(seat, { pointerId: 1, clientX: 200, clientY: 240 })
  fireEvent.pointerMove(viewport, { pointerId: 1, clientX: 400, clientY: 240 })
  expect(move).not.toHaveBeenCalled()
  fireEvent.pointerUp(viewport, { pointerId: 1, clientX: 400, clientY: 240 })
  expect(move).toHaveBeenCalledExactlyOnceWith('st_1', { x: 0.5, y: 0.5 })
  move.mockClear()
  fireEvent.pointerDown(seat, { pointerId: 2, clientX: 200, clientY: 240 })
  fireEvent.pointerMove(viewport, { pointerId: 2, clientX: 400, clientY: 240 })
  fireEvent.pointerCancel(viewport, { pointerId: 2 })
  expect(move).not.toHaveBeenCalled()
  fireEvent.keyDown(seat, { key: 'ArrowRight' })
  expect(move).toHaveBeenLastCalledWith('st_1', { x: 0.255, y: 0.5 })
  fireEvent.keyDown(seat, { key: 'ArrowUp', shiftKey: true })
  expect(move).toHaveBeenLastCalledWith('st_1', { x: 0.25, y: 0.48 })
})

test('双指缩放取消拖点，不误增或移动座位', () => {
  const { viewport, seat, place, move } = plan()
  fireEvent.pointerDown(seat, { pointerId: 1, clientX: 200, clientY: 240 })
  fireEvent.pointerDown(viewport, { pointerId: 2, clientX: 400, clientY: 240 })
  fireEvent.pointerMove(viewport, { pointerId: 2, clientX: 600, clientY: 240 })
  expect(screen.getByText(/200%/)).toBeTruthy()
  fireEvent.pointerUp(viewport, { pointerId: 2, clientX: 600, clientY: 240 })
  fireEvent.pointerUp(viewport, { pointerId: 1, clientX: 200, clientY: 240 })
  expect(place).not.toHaveBeenCalled()
  expect(move).not.toHaveBeenCalled()
  fireEvent.click(screen.getByRole('button', { name: '适应画面' }))
  expect(screen.getByText(/100%/)).toBeTruthy()
})
