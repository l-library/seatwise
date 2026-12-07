import { act, cleanup, renderHook, waitFor } from '@testing-library/react'
import { afterEach, expect, test, vi } from 'vitest'
import { useQuery } from './requestState'

afterEach(cleanup)

test('新筛选先返回时，忽略被取消但仍迟到的旧结果', async () => {
  let resolveOld!: (value: string) => void
  let resolveLatest!: (value: string) => void
  const old = new Promise<string>((resolve) => { resolveOld = resolve })
  const latest = new Promise<string>((resolve) => { resolveLatest = resolve })
  const first = vi.fn((_signal: AbortSignal) => old)
  const second = vi.fn((_signal: AbortSignal) => latest)
  const { result, rerender } = renderHook(({ load }) => useQuery(load), { initialProps: { load: first } })
  const oldSignal = first.mock.calls[0][0]
  rerender({ load: second })
  expect(oldSignal.aborted).toBe(true)
  expect(result.current).toEqual({ loading: true })
  await act(async () => resolveLatest('北区'))
  await waitFor(() => expect(result.current).toEqual({ loading: false, data: '北区' }))
  await act(async () => resolveOld('东区'))
  expect(result.current).toEqual({ loading: false, data: '北区' })
})
