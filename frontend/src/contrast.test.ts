/// <reference types="node" />
// @vitest-environment node
import { readFileSync } from 'node:fs'
import { expect, test } from 'vitest'

const css = readFileSync('src/index.css', 'utf8')
function rgb(hex: string) {
  const value = hex.replace('#', '')
  const full = value.length === 3 ? [...value].map((digit) => digit + digit).join('') : value
  return [0, 2, 4].map((index) => parseInt(full.slice(index, index + 2), 16) / 255)
}
function luminance(color: number[]) {
  return color.reduce((sum, value, index) => sum + (value <= 0.04045 ? value / 12.92 : ((value + 0.055) / 1.055) ** 2.4) * [0.2126, 0.7152, 0.0722][index]!, 0)
}
function contrast(first: number[], second: number[]) {
  const [a, b] = [luminance(first), luminance(second)].sort((x, y) => y - x)
  return (a! + 0.05) / (b! + 0.05)
}
test('浅色与暗色主题正文、次要文案、标题和主按钮对比度至少 4.5:1', () => {
  const themes = [...css.matchAll(/:root\s*\{([^}]+)\}/g)].map((match) => Object.fromEntries([...match[1]!.matchAll(/(--[\w-]+):\s*(#[0-9a-f]+);/g)].map((item) => [item[1], item[2]])))
  expect(themes).toHaveLength(2)
  for (const theme of themes) {
    for (const text of ['--text', '--text-h', '--muted']) {
      for (const background of ['--canvas', '--surface']) expect(contrast(rgb(theme[text]!), rgb(theme[background]!)), `${text} on ${background}`).toBeGreaterThanOrEqual(4.5)
    }
    for (const background of ['--accent', '--accent-hover']) expect(contrast(rgb('#fff'), rgb(theme[background]!)), `primary on ${background}`).toBeGreaterThanOrEqual(4.5)
  }
})
test('登录渐变每个色标上的 80% 白色小字至少 4.5:1', () => {
  const hero = css.match(/background: linear-gradient\(145deg,([^;]+);/)![1]!
  const stops = [...hero.matchAll(/#[0-9a-f]{6}/g)]
  expect(stops).toHaveLength(3)
  for (const stop of stops) {
    const background = rgb(stop[0])
    const foreground = background.map((channel) => 0.8 + channel * 0.2)
    expect(contrast(foreground, background), `login hero ${stop[0]}`).toBeGreaterThanOrEqual(4.5)
  }
})
