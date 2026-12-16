export function nextSeatLabel(seats: { label: string }[], prefix: string, start: number, digits: number) {
  if (!Number.isSafeInteger(start) || start < 0 || !Number.isInteger(digits) || digits < 1 || digits > 12) {
    throw new Error('起始编号须为非负安全整数，位数须为 1–12。')
  }
  const used = new Set(seats.map((seat) => seat.label.toLowerCase()))
  let number = start
  while (Number.isSafeInteger(number)) {
    const label = prefix + String(number).padStart(digits, '0')
    if (label.length > 32) throw new Error('编号超过 32 字符，请缩短前缀或位数。')
    if (!used.has(label.toLowerCase())) return { label, next: number + 1 }
    number++
  }
  throw new Error('编号已超出安全整数范围。')
}
