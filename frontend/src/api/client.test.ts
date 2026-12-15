import { afterEach, expect, expectTypeOf, test, vi } from 'vitest'
import type { components } from './schema'
import { ApiError, apiGet, apiGetReportCsv, apiPost } from './client'

afterEach(() => {
  vi.unstubAllGlobals()
  vi.unstubAllEnvs()
})

function stubFetch(res: () => Response) {
  const fetchMock = vi.fn()
  fetchMock.mockImplementation(() => Promise.resolve(res()))
  vi.stubGlobal('fetch', fetchMock)
  return fetchMock
}

test('200: 解析 JSON，带 token 时发 Authorization，无 token 时不发', async () => {
  const fetchMock = stubFetch(
    () =>
      new Response(JSON.stringify({ zones: [] }), {
        status: 200,
        headers: { 'content-type': 'application/json' },
      }),
  )

  const zones = await apiGet('/zones', { token: 'tok_1' })
  expect(zones).toEqual({ zones: [] })
  const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit]
  expect(url).toBe('/api/v1/zones')
  expect(new Headers(init.headers).get('authorization')).toBe('Bearer tok_1')

  await apiGet('/zones')
  const [, secondInit] = fetchMock.mock.calls[1] as unknown as [string, RequestInit]
  expect(new Headers(secondInit.headers).get('authorization')).toBeNull()
})

test('202 模拟受理保留任务号与轮询间隔，类型不再退化为 undefined', async () => {
  const accepted = { simulation_id: 'sim-15-20', status: 'QUEUED', poll_after_seconds: 2 }
  stubFetch(() => Response.json(accepted, { status: 202 }))
  const result = await apiPost('/admin/simulations', { baseline: 'current', candidate_params: { grace_period_minutes: 20 }, window: { from: '2026-11-01', to: '2026-11-29' } }, {})
  expectTypeOf(result).toEqualTypeOf<components['schemas']['SimulationAccepted']>()
  expect(result).toEqual(accepted)
})

test('problem+json 错误体映射为带 code 与 trace_id 的 ApiError', async () => {
  stubFetch(
    () =>
      new Response(
        JSON.stringify({
          type: 'https://seatwise.local/problems/seat-taken',
          title: '该座位刚被占用',
          status: 409,
          code: 'SEAT_TAKEN',
          detail: '座位已被预约',
          trace_id: '4b1c9f2e8a7d',
        }),
        { status: 409, headers: { 'content-type': 'application/problem+json' } },
      ),
  )

  let thrown: unknown
  try {
    await apiGet('/zones')
  } catch (error) {
    thrown = error
  }
  expect(thrown).toBeInstanceOf(ApiError)
  const apiError = thrown as ApiError
  expect(apiError.status).toBe(409)
  expect(apiError.code).toBe('SEAT_TAKEN')
  expect(apiError.title).toBe('该座位刚被占用')
  expect(apiError.trace_id).toBe('4b1c9f2e8a7d')
})

/** 204 响应无法用真实 Response 携带非法残体（构造器对 null-body 状态抛 TypeError），
 * 用最小假体模拟违规网关：带 json content-type 且残留无法解析的载荷。 */
function fakeResponse(status: number, contentType: string, text: string): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: new Headers({ 'content-type': contentType }),
    text: () => Promise.resolve(text),
  } as unknown as Response
}

test('204 与空体返回 undefined，Idempotency-Key 由调用方显式传入', async () => {
  const fetchMock = stubFetch(() => new Response(null, { status: 204 }))

  const result = await apiPost('/auth/logout', undefined, { idempotencyKey: 'key-7' })
  expect(result).toBeUndefined()
  const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit]
  expect(url).toBe('/api/v1/auth/logout')
  expect(new Headers(init.headers).get('idempotency-key')).toBe('key-7')
})

test('401 触发 onUnauthorized 回调并抛 ApiError', async () => {
  stubFetch(
    () =>
      new Response(
        JSON.stringify({
          type: 'about:blank',
          title: '未认证',
          status: 401,
          code: 'UNAUTHENTICATED',
          detail: '令牌缺失或过期',
          trace_id: 'a1b2c3',
        }),
        { status: 401, headers: { 'content-type': 'application/problem+json' } },
      ),
  )
  const onUnauthorized = vi.fn()

  await expect(apiGet('/auth/me', { onUnauthorized })).rejects.toBeInstanceOf(ApiError)
  expect(onUnauthorized).toHaveBeenCalledOnce()
})

test('204 带 json content-type 与残体时返回 undefined，不尝试 JSON 解析', async () => {
  stubFetch(() => fakeResponse(204, 'application/json', 'NO_CONTENT'))

  const result = await apiPost('/auth/logout', undefined, { idempotencyKey: 'key-204' })
  expect(result).toBeUndefined()
})

test.each([{ dev: true, flag: undefined }, { dev: true, flag: '1' }, { dev: false, flag: 'true' }])(
  '未显式启用的开发环境和生产均不以 mock 替代真实失败（DEV=$dev，flag=$flag）', async ({ dev, flag }) => {
    vi.stubEnv('DEV', dev)
    vi.stubEnv('VITE_SEATWISE_MOCK', flag)
    const fetchMock = vi.fn().mockRejectedValue(new TypeError('网络不可用'))
    vi.stubGlobal('fetch', fetchMock)
    await expect(apiPost('/auth/login', { username: 'student', password: 'demo' }, {})).rejects.toThrow('网络不可用')
    expect(fetchMock).toHaveBeenCalledOnce()
  },
)

test('仅显式开发 mock 拦截登录，凭据和后续 bearer 都会校验', async () => {
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'true')
  const fetchMock = vi.fn()
  vi.stubGlobal('fetch', fetchMock)
  await expect(apiPost('/auth/login', { username: 'admin', password: 'wrong' }, {})).rejects.toMatchObject({ status: 401 })
  await expect(apiGet('/auth/me', { token: 'ADMIN' })).rejects.toMatchObject({ status: 401 })
  const session = await apiPost('/auth/login', { username: 'student', password: 'demo' }, {})
  expect(await apiGet('/auth/me', { token: session.access_token })).toMatchObject({ role: 'STUDENT' })
  await apiPost('/auth/logout', undefined, { token: session.access_token })
  await expect(apiGet('/auth/me', { token: session.access_token })).rejects.toMatchObject({ status: 401 })
  expect(fetchMock).not.toHaveBeenCalled()
})

test('CSV 保留认证和 Problem 错误，API 返回 HTML 时不下载或吞掉错误', async () => {
  const fetchMock = stubFetch(() => Response.json({
    type: 'about:blank', title: '未认证', status: 401, code: 'UNAUTHENTICATED', detail: '令牌过期', trace_id: 'csv-1',
  }, { status: 401, headers: { 'content-type': 'application/problem+json' } }))
  const onUnauthorized = vi.fn()
  await expect(apiGetReportCsv('waste', { token: 'report-token', onUnauthorized })).rejects.toMatchObject({
    status: 401, code: 'UNAUTHENTICATED', detail: '令牌过期', trace_id: 'csv-1',
  })
  expect(onUnauthorized).toHaveBeenCalledOnce()
  expect(new Headers(fetchMock.mock.calls[0][1].headers).get('authorization')).toBe('Bearer report-token')
  stubFetch(() => new Response('<html>fallback</html>', { headers: { 'content-type': 'text/html' } }))
  await expect(apiGetReportCsv('waste', {})).rejects.toThrow('API 未返回预期的 CSV')
  await expect(apiGet('/zones')).rejects.toThrow('API 未返回预期的 JSON')
})
