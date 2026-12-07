import { useCallback, useState, type ReactNode } from 'react'
import { apiGet } from '../api/client'
import type { components } from '../api/schema'
import { authOptions } from '../auth/session'
import AppealDetails from './AppealDetails'
import RequestError from './RequestError'
import { useQuery } from './requestState'

export default function AppealLookup({ id, children }: { id: string; children?: (appeal: components['schemas']['Appeal']) => ReactNode }) {
  const [revision, setRevision] = useState(0)
  const load = useCallback((signal: AbortSignal) => apiGet('/appeals/{appeal_id}', {
    ...authOptions(signal), pathParams: { appeal_id: id },
  }), [id])
  const result = useQuery(load, revision)
  if (result.loading) return <p role="status">正在读取工单详情…</p>
  if ('error' in result) return <RequestError error={result.error} retry={() => setRevision((value) => value + 1)} />
  return children ? children(result.data) : <AppealDetails appeal={result.data} />
}
