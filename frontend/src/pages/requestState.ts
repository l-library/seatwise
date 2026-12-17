import { useEffect, useRef, useState } from 'react'
import { newIdempotencyKey } from '../api/idempotency'

type Query<T> = { loading: true } | { loading: false; data: T } | { loading: false; error: unknown }

export function useQuery<T>(load: (signal: AbortSignal) => Promise<T>, revision = 0, retainData = false): Query<T> {
  const [result, setResult] = useState<{ load: typeof load; revision: number; query: Query<T> }>()
  useEffect(() => {
    const controller = new AbortController()
    const settle = (query: Query<T>) => {
      if (!controller.signal.aborted) setResult({ load, revision, query })
    }
    void load(controller.signal).then(
      (data) => settle({ loading: false, data }),
      (error: unknown) => settle({ loading: false, error }),
    )
    return () => controller.abort()
  }, [load, revision])
  if (result?.load === load && result.revision === revision) return result.query
  return retainData && result?.load === load && !result.query.loading && 'data' in result.query
    ? result.query : { loading: true }
}

export function useWrite() {
  const active = useRef<AbortController | null>(null)
  const key = useRef<string | undefined>(undefined)
  const [pending, setPending] = useState(false)
  const [error, setError] = useState<unknown>()

  useEffect(() => () => { active.current?.abort() }, [])

  function edited() {
    key.current = undefined
    setError(undefined)
  }

  async function run<T>(write: (key: string, signal: AbortSignal) => Promise<T>): Promise<T | undefined> {
    if (active.current) return undefined
    const controller = new AbortController()
    active.current = controller
    setPending(true)
    setError(undefined)
    try {
      const value = await write(key.current ??= newIdempotencyKey(), controller.signal)
      if (!controller.signal.aborted) {
        key.current = undefined
        return value
      }
    } catch (cause) {
      if (!controller.signal.aborted) setError(cause)
    } finally {
      active.current = null
      if (!controller.signal.aborted) setPending(false)
    }
    return undefined
  }

  return { pending, error, edited, run }
}
