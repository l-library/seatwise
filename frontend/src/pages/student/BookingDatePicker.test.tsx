import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, expect, test, vi } from 'vitest'
import BookingDatePicker from './BookingDatePicker'

afterEach(() => { cleanup(); vi.useRealTimers() })

function openCalendar(value: string, min: string) {
  const change = vi.fn()
  const { container } = render(<BookingDatePicker value={value} min={min} onChange={change} />)
  // jsdom does not implement the native dialog methods.
  const dialog = container.querySelector('dialog')!
  dialog.showModal = () => dialog.setAttribute('open', '')
  dialog.close = () => { dialog.removeAttribute('open'); fireEvent(dialog, new Event('close')) }
  fireEvent.click(screen.getByRole('button', { name: '日期' }))
  return { change, dialog }
}

test('过去日期禁用、今天与选中日期分别标记，今天仍然可以选择', () => {
  vi.setSystemTime(new Date('2030-03-17T16:30:00Z'))
  const { change } = openCalendar('2030-03-19', '2030-03-18')
  const yesterday = screen.getByRole<HTMLButtonElement>('button', { name: '2030-03-17，不可选' })
  const today = screen.getByRole<HTMLButtonElement>('button', { name: '2030-03-18，今天，可选' })
  const selected = screen.getByRole('button', { name: '2030-03-19，已选' })
  expect(yesterday.disabled).toBe(true)
  expect(yesterday.closest('td')?.classList.contains('rdp-disabled')).toBe(true)
  expect(today.disabled).toBe(false)
  expect(today.closest('td')?.classList.contains('rdp-today')).toBe(true)
  expect(selected.closest('td')?.classList.contains('rdp-selected')).toBe(true)
  fireEvent.click(yesterday)
  expect(change).not.toHaveBeenCalled()
  fireEvent.click(today)
  expect(change).toHaveBeenCalledExactlyOnceWith('2030-03-18')
  expect(screen.queryByRole('dialog')).toBeNull()
  expect(screen.getByRole('button', { name: '日期' }).getAttribute('aria-expanded')).toBe('false')
})

test('跨年与闰年日期可选择，关闭不修改原值', () => {
  const { change } = openCalendar('2032-02-29', '2031-12-31')
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '2032-02-29，已选' }).disabled).toBe(false)
  fireEvent.click(screen.getByRole('button', { name: '上个月' }))
  fireEvent.click(screen.getByRole('button', { name: '上个月' }))
  expect(screen.getByRole('button', { name: '上个月' }).getAttribute('aria-disabled')).toBe('true')
  fireEvent.click(screen.getByRole('button', { name: '上个月' }))
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '2031-12-30，不可选' }).disabled).toBe(true)
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '2031-12-31，今天，可选' }).disabled).toBe(false)
  fireEvent.click(screen.getByRole('button', { name: '关闭日历' }))
  expect(change).not.toHaveBeenCalled()
})
