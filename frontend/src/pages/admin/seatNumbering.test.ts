import { expect, test } from 'vitest'
import { nextSeatLabel } from './seatNumbering'

test('自动编号支持前缀、补零、起始值，并跳过不区分大小写的已有名称', () => {
  expect(nextSeatLabel([{ label: 'a-008' }, { label: 'A-009' }, { label: 'A-011' }], 'A-', 8, 3))
    .toEqual({ label: 'A-010', next: 11 })
  expect(nextSeatLabel([], '', 0, 2)).toEqual({ label: '00', next: 1 })
  expect(nextSeatLabel([], '东区-', 100, 2)).toEqual({ label: '东区-100', next: 101 })
})

test('无效数字和超长名称不进入新增流程', () => {
  for (const value of [-1, 1.5, Number.NaN, Number.MAX_SAFE_INTEGER + 1]) {
    expect(() => nextSeatLabel([], '', value, 3)).toThrow()
  }
  for (const digits of [0, 13, 1.5]) expect(() => nextSeatLabel([], '', 1, digits)).toThrow()
  expect(() => nextSeatLabel([], 'a'.repeat(31), 1, 3)).toThrow('32')
})
