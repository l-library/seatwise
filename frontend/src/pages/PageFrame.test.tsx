import { cleanup, render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, test } from 'vitest'
import PageFrame from './PageFrame'

afterEach(cleanup)

test.each(['学生端', '管理端', '运维端'] as const)('%s 的页面标题作为唯一可见 h1 展示', (title) => {
  render(<MemoryRouter><PageFrame title={title} links={[{ to: '/student', label: '找座预约' }]}><p>页面内容</p></PageFrame></MemoryRouter>)
  const headings = screen.getAllByRole('heading', { level: 1 })
  expect(headings).toHaveLength(1)
  expect(headings[0].textContent).toBe(title)
  expect(headings[0].className).not.toContain('sr-only')
  expect(screen.getByRole('link', { name: '找座预约' })).toBeTruthy()
})
