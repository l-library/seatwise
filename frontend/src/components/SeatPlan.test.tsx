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

test('公开视图用不带文字的圆点标记显示状态，窄视口保留不重叠的最小宽度', () => {
  vi.stubGlobal('PointerEvent', TestPointerEvent)
  const select = vi.fn()
  render(<SeatPlan src="blob:plan" width={400} height={300} selected="a" onSelect={select} seats={[
    { id: 'a', label: 'A-01', status: 'AVAILABLE', x: 0.2, y: 0.5 },
    { id: 'b', label: 'A-02', status: 'AVAILABLE', x: 0.24, y: 0.5 },
    { id: 'c', label: 'A-03', status: 'BOOKED', x: 0.5, y: 0.5 },
    { id: 'd', label: 'A-04', status: 'CLOSED', x: 0.6, y: 0.5 },
  ]} />)
  const viewport = screen.getByRole('region', { name: '座位平面图' })
  expect(viewport.style.minWidth).toBe('740px')
  expect(viewport.style.minHeight).toBe('565px')
  expect(viewport.parentElement?.classList.contains('overflow-x-auto')).toBe(true)
  const selected = screen.getByRole('button', { name: 'A-01 · 可预约' })
  expect(selected.className).toBe('sw-seat-marker')
  expect(selected.textContent).toBe('')
  expect(selected.getAttribute('data-state')).toBe('selected')
  expect(selected.getAttribute('data-label')).toBe('A-01')
  expect(selected.getAttribute('aria-pressed')).toBe('true')
  expect(selected.getAttribute('title')).toBe('A-01 · 可预约')
  const available = screen.getByRole<HTMLButtonElement>('button', { name: 'A-02 · 可预约' })
  expect(available.getAttribute('data-state')).toBe('available')
  expect(available.disabled).toBe(false)
  expect(available.textContent).toBe('')
  fireEvent.click(available)
  expect(select).toHaveBeenCalledWith('b')
  const booked = screen.getByRole<HTMLButtonElement>('button', { name: 'A-03 · 已占用' })
  expect(booked.getAttribute('data-state')).toBe('occupied')
  expect(booked.disabled).toBe(true)
  expect(booked.textContent).toBe('')
  const closed = screen.getByRole<HTMLButtonElement>('button', { name: 'A-04 · 暂不可用' })
  expect(closed.getAttribute('data-state')).toBe('unavailable')
  expect(closed.disabled).toBe(true)
})
