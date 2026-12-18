import type { components, paths } from './schema'

/** 基址与 docs/openapi.yaml 的 servers 声明一致。 */
const BASE_PATH = '/api/v1'

/** RFC 9457 problem+json（spec Problem schema）映射出的类型化错误。 */
export class ApiError extends Error {
  readonly status: number
  readonly code: components['schemas']['ErrorCode'] | undefined
  readonly title: string
  readonly type: string | undefined
  readonly detail: string | undefined
  readonly trace_id: string | undefined
  readonly problem: components['schemas']['Problem'] | undefined

  constructor(init: {
    status: number
    title: string
    code?: components['schemas']['ErrorCode']
    type?: string
    detail?: string
    trace_id?: string
    problem?: components['schemas']['Problem']
  }) {
    super(`${init.status} ${init.title}${init.code ? ` (${init.code})` : ''}`)
    this.name = 'ApiError'
    this.status = init.status
    this.code = init.code
    this.title = init.title
    this.type = init.type
    this.detail = init.detail
    this.trace_id = init.trace_id
    this.problem = init.problem
  }
}

type Method = 'get' | 'post' | 'patch' | 'delete'

/** 某个方法可用的 path 模板集合；用 GET 调 POST-only 路径在编译期报错。 */
type PathOf<M extends Method> = {
  [P in keyof paths]: paths[P][M] extends undefined ? never : P
}[keyof paths]

/** 从 paths 提取某个 path 的操作类型；不支持则为 never，让错误调用在编译期失败。 */
type Operation<P extends keyof paths, M extends Method> =
  paths[P] extends { [K in M]: infer Op } ? (Op extends undefined ? never : Op) : never

/** 请求体类型；无请求体的端点为 undefined。 */
type RequestBody<Op> =
  Op extends { requestBody: { content: { 'application/json': infer Body } } } ? Body : undefined

/**
 * 成功（2xx）响应体类型。只有 204 的端点（如 POST /auth/logout）落到 undefined，
 * 不会索引到 never。
 */
type SuccessBody<Op> =
  Op extends { responses: { 200: { content: { 'application/json': infer Body } } } } ? Body
  : Op extends { responses: { 201: { content: { 'application/json': infer Body } } } } ? Body
  : Op extends { responses: { 202: { content: { 'application/json': infer Body } } } } ? Body
  : undefined

/**
 * Idempotency-Key 必须由调用方显式传入（API.md 1.6：同一逻辑操作重试间复用），
 * 封装不自动生成。spec 里要求该头的操作为必填，其余可选。
 */
type IdempotencyOptions<Op> =
  Op extends { parameters: { header: { 'Idempotency-Key': string } } }
    ? { idempotencyKey: string }
    : { idempotencyKey?: string }

interface RequestOptions {
  token?: string
  /** 签到设备令牌，只通过 X-Device-Token 发送，不占用用户 Authorization 通道。 */
  deviceToken?: string
  /** 路径参数，替换 path 里的 {placeholder}；刻意保持松类型，不做逐段泛型替换。 */
  pathParams?: Record<string, string>
  query?: Record<string, string>
  /** 401 时回调（如跳登录）；封装不 import router，避免循环依赖。 */
  onUnauthorized?: () => void
  signal?: AbortSignal
}

function buildUrl(path: string, opts: RequestOptions): string {
  const filled = path.replace(/\{([^{}]+)\}/g, (_, key: string) => {
    const value = opts.pathParams?.[key]
    if (!value || value === '.' || value === '..') throw new Error('缺少或无效的 API 路径参数。')
    return encodeURIComponent(value)
  })
  const search = opts.query ? new URLSearchParams(opts.query).toString() : ''
  return `${BASE_PATH}${filled}${search === '' ? '' : `?${search}`}`
}

function isProblem(value: unknown): value is components['schemas']['Problem'] {
  return (
    typeof value === 'object' &&
    value !== null &&
    'code' in value && typeof value.code === 'string' &&
    'trace_id' in value && typeof value.trace_id === 'string' &&
    'title' in value && typeof value.title === 'string' &&
    'detail' in value && typeof value.detail === 'string' &&
    'type' in value && typeof value.type === 'string'
  )
}

async function toApiError(res: Response): Promise<ApiError> {
  const body: unknown = await res
    .text()
    .then((text) => (text === '' ? undefined : JSON.parse(text)))
    .catch(() => undefined)
  if (isProblem(body)) {
    return new ApiError({
      status: res.status,
      title: body.title,
      code: body.code,
      type: body.type,
      detail: body.detail,
      trace_id: body.trace_id,
      problem: body,
    })
  }
  return new ApiError({ status: res.status, title: res.statusText || `HTTP ${res.status}` })
}

async function performRequest(
  method: 'GET' | 'POST' | 'PATCH' | 'DELETE',
  path: string,
  opts: RequestOptions & { idempotencyKey?: string },
  body?: unknown,
  accept = 'application/json',
): Promise<Response> {
  const headers: Record<string, string> = {
    Accept: `${accept}, application/problem+json`,
  }
  if (opts.token) headers.Authorization = `Bearer ${opts.token}`
  if (opts.deviceToken) headers['X-Device-Token'] = opts.deviceToken
  if (opts.idempotencyKey) headers['Idempotency-Key'] = opts.idempotencyKey
  const multipart = body instanceof FormData
  if (body !== undefined && !multipart) headers['Content-Type'] = 'application/json'

  const url = buildUrl(path, opts)
  const init: RequestInit = {
    method,
    headers,
    signal: opts.signal,
    body: multipart ? body : body === undefined ? undefined : JSON.stringify(body),
  }
  const res = import.meta.env.DEV && import.meta.env.VITE_SEATWISE_MOCK === 'true'
    ? await (await import('./weekTwoMock')).mockFetch(url, init)
    : await fetch(url, init)
  if (res.status === 401) opts.onUnauthorized?.()
  opts.signal?.throwIfAborted()

  if (!res.ok) throw await toApiError(res)
  return res
}

async function requestJson(
  method: 'GET' | 'POST' | 'PATCH' | 'DELETE',
  path: string,
  opts: RequestOptions & { idempotencyKey?: string },
  body?: unknown,
): Promise<unknown> {
  const res = await performRequest(method, path, opts, body)
  if (res.status === 204) return undefined
  const contentType = res.headers.get('content-type')?.split(';')[0].trim().toLowerCase()
  if (contentType !== 'application/json') throw new Error('API 未返回预期的 JSON，请确认服务已接通。')
  try {
    return await res.json()
  } catch {
    throw new Error('API 返回了无法读取的 JSON，请稍后重试。')
  }
}

type ReportOperation = Operation<'/admin/reports/{report_key}', 'get'>

export async function apiGetReportCsv(
  reportKey: ReportOperation['parameters']['path']['report_key'],
  opts: RequestOptions,
): Promise<Blob> {
  const res = await performRequest('GET', '/admin/reports/{report_key}', {
    ...opts,
    pathParams: { report_key: reportKey },
    query: { ...opts.query, format: 'csv' },
  }, undefined, 'text/csv')
  if (res.headers.get('content-type')?.split(';')[0].trim().toLowerCase() !== 'text/csv') {
    throw new Error('API 未返回预期的 CSV，未下载文件。')
  }
  return res.blob()
}

type ImportSeatsOperation = Operation<'/admin/zones/{zone_id}/seats/import', 'post'>

export async function apiImportSeats(
  zoneId: ImportSeatsOperation['parameters']['path']['zone_id'],
  file: File,
  reason: string,
  opts: RequestOptions & IdempotencyOptions<ImportSeatsOperation>,
): Promise<SuccessBody<ImportSeatsOperation>> {
  const fields = new FormData()
  const field: keyof ImportSeatsOperation['requestBody']['content']['multipart/form-data'] = 'file'
  fields.set(field, file)
  fields.set('reason', reason)
  return requestJson('POST', '/admin/zones/{zone_id}/seats/import', { ...opts, pathParams: { zone_id: zoneId } }, fields) as Promise<SuccessBody<ImportSeatsOperation>>
}

type LayoutOperation = Operation<'/admin/zones/{zone_id}/layout', 'post'>

export async function apiSaveSeatLayout(
  zoneId: string,
  layout: components['schemas']['SeatLayoutSaveRequest'],
  image: File | undefined,
  opts: RequestOptions & IdempotencyOptions<LayoutOperation>,
): Promise<components['schemas']['SeatLayout']> {
  const fields = new FormData()
  fields.set('layout', JSON.stringify(layout))
  if (image) fields.set('image', image)
  return requestJson('POST', '/admin/zones/{zone_id}/layout', {
    ...opts, pathParams: { zone_id: zoneId },
  }, fields) as Promise<components['schemas']['SeatLayout']>
}

export async function apiGetSeatLayoutImage(zoneId: string, version: number, opts: RequestOptions): Promise<Blob> {
  const res = await performRequest('GET', '/zones/{zone_id}/layout/image', {
    ...opts, pathParams: { zone_id: zoneId }, query: { version: String(version) },
  }, undefined, 'image/png, image/jpeg, image/webp')
  if (!['image/png', 'image/jpeg', 'image/webp'].includes(res.headers.get('content-type')?.split(';')[0] ?? '')) {
    throw new Error('平面图响应格式不正确。')
  }
  return res.blob()
}

export async function apiGet<P extends PathOf<'get'>>(
  path: P,
  opts: RequestOptions = {},
): Promise<SuccessBody<Operation<P, 'get'>>> {
  return requestJson('GET', path, opts) as Promise<SuccessBody<Operation<P, 'get'>>>
}

export async function apiPost<P extends PathOf<'post'>>(
  path: P,
  body: RequestBody<Operation<P, 'post'>>,
  opts: IdempotencyOptions<Operation<P, 'post'>> & RequestOptions,
): Promise<SuccessBody<Operation<P, 'post'>>> {
  return requestJson('POST', path, opts, body) as Promise<SuccessBody<Operation<P, 'post'>>>
}

export async function apiPatch<P extends PathOf<'patch'>>(
  path: P,
  body: RequestBody<Operation<P, 'patch'>>,
  opts: IdempotencyOptions<Operation<P, 'patch'>> & RequestOptions,
): Promise<SuccessBody<Operation<P, 'patch'>>> {
  return requestJson('PATCH', path, opts, body) as Promise<SuccessBody<Operation<P, 'patch'>>>
}

export async function apiDelete<P extends PathOf<'delete'>>(
  path: P,
  opts: IdempotencyOptions<Operation<P, 'delete'>> & RequestOptions =
    {} as IdempotencyOptions<Operation<P, 'delete'>> & RequestOptions,
): Promise<SuccessBody<Operation<P, 'delete'>>> {
  return requestJson('DELETE', path, opts) as Promise<SuccessBody<Operation<P, 'delete'>>>
}
