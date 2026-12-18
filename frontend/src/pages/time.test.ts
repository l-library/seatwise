import { afterEach, expect, test, vi } from 'vitest'
import { displayClock, displayDate, shiftDate, utcToday } from './time'

afterEach(() => { vi.useRealTimers() })

test('日期与时钟始终按北京时间显示，包含跨日和零点', () => {
  expect(displayDate('2030-03-18T16:30:00Z')).toBe('2030-03-19')
  expect(displayClock('2030-03-18T16:30:00Z')).toBe('00:30')
  expect(displayClock('2030-03-19T00:00:00+08:00')).toBe('00:00')
  expect(displayDate('2030-03-19T00:00:00+08:00')).toBe('2030-03-19')
})

test('无效时间保留原始值，不抛出格式化异常', () => {
  expect(displayDate('invalid')).toBe('invalid')
  expect(displayClock('invalid')).toBe('invalid')
})

test('UTC 今天和日期偏移不随浏览器时区改变，跨月跨闰年正确', () => {
  vi.useFakeTimers()
  vi.setSystemTime(new Date('2026-12-18T07:30:00Z'))
  expect(utcToday()).toBe('2026-12-18')
  vi.setSystemTime(new Date('2026-12-17T16:30:00Z'))
  expect(utcToday()).toBe('2026-12-17')
  expect(shiftDate('2026-12-31', 1)).toBe('2027-01-01')
  expect(shiftDate('2028-03-01', -1)).toBe('2028-02-29')
})
