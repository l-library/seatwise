import { expect, test } from 'vitest'
import { displayClock, displayDate } from './time'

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
