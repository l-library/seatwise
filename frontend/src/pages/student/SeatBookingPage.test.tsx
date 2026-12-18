import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { createMemoryRouter, RouterProvider } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import { apiPost } from '../../api/client'
import { mockFetch } from '../../api/weekTwoMock'
import { clearSession, writeSession } from '../../auth/session'
import { routes } from '../../app/router'

afterEach(() => {
  cleanup()
  clearSession()
  vi.unstubAllEnvs()
  vi.useRealTimers()
})

function renderStudent() {
  render(<RouterProvider router={createMemoryRouter(routes, { initialEntries: ['/student'] })} />)
}

test('三次点击预约，单击打开我的预约，座位码签到和主动离座留痕', async () => {
  vi.setSystemTime(new Date('2030-03-18T09:50:00+08:00'))
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'true')
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  renderStudent()
  expect(screen.queryByText('演示/mock，未真实联调')).toBeNull()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  let bookingClicks = 0
  function click(element: HTMLElement) { bookingClicks++; fireEvent.click(element) }
  click(find)
  click(await screen.findByRole('button', { name: 'E-01，可预约' }))
  expect(screen.getByRole('heading', { name: '确认预约信息' })).toBeTruthy()
  expect(await screen.findByText('请在预约开始后 15 分钟内到达座位完成签到；逾期记爽约（-5 分）并自动释放座位。')).toBeTruthy()
  expect(screen.getByRole<HTMLButtonElement>('button', { name: 'E-03，暂不可用' }).disabled).toBe(true)
  expect(screen.getByText('学生')).toBeTruthy()
  click(screen.getByRole('button', { name: '确认预约' }))
  expect(await screen.findByRole('heading', { name: '预约已提交' })).toBeTruthy()
  expect(bookingClicks).toBe(3)
  const success = within(screen.getByRole('heading', { name: '预约已提交' }).closest('section')!)
  expect(success.getByText('东区')).toBeTruthy()
  expect(success.getByText('E-01')).toBeTruthy()
  expect(success.getByText('2030-03-18')).toBeTruthy()
  expect(success.getByText('10:00')).toBeTruthy()
  expect(success.getByText('11:00')).toBeTruthy()
  expect(success.getByText(/请于 10:15 前到达座位完成签到（窗口 10:00–10:15）。.*逾期未签到将自动释放座位并记爽约（-5 分）。/)).toBeTruthy()
  expect(success.getByText(/进入“我的预约”后，可扫描签到设备上的二维码，或输入现场座位码完成签到。/)).toBeTruthy()

  fireEvent.click(screen.getByRole('link', { name: '我的预约' }))
  const card = within((await screen.findAllByRole('heading', { name: '东区 E-01' }))[0].closest('article')!)
  expect(screen.queryByText(/演示码|演示\/mock/)).toBeNull()
  const code = card.getByRole<HTMLInputElement>('textbox', { name: '现场座位码' })
  expect(code.disabled).toBe(true)
  const checkIn = card.getByRole<HTMLButtonElement>('button', { name: '签到' })
  expect(checkIn.disabled).toBe(true)
  expect(card.getByText('将于 10:00 开放签到')).toBeTruthy()
  fireEvent.click(checkIn)
  expect(card.queryByRole('alert')).toBeNull()
  expect(card.getByText('签到窗口：10:00 – 10:15（逾期未签到将自动释放并按爽约规则计分）')).toBeTruthy()
  expect(card.getByText('无法扫码时，可输入现场座位码完成签到。')).toBeTruthy()
  vi.setSystemTime(new Date('2030-03-18T10:00:00+08:00'))
  await waitFor(() => expect(checkIn.disabled).toBe(false), { timeout: 2_000 })
  fireEvent.change(code, { target: { value: 'wrong-code' } })
  fireEvent.click(checkIn)
  expect(await card.findByText('座位码不正确，请核对现场座位码后重新输入。')).toBeTruthy()
  expect(card.getByRole('alert').closest('form')).toBe(code.closest('form'))
  expect(card.queryByText(/HTTP|PENDING_CHECKIN|追踪编号/)).toBeNull()
  fireEvent.change(code, { target: { value: 'demo-E-01' } })
  fireEvent.click(checkIn)
  fireEvent.click(await card.findByRole('button', { name: '暂离' }))
  fireEvent.click(await card.findByRole('button', { name: '返回座位' }))
  await card.findByText('使用中')
  fireEvent.click(card.getByRole('button', { name: '主动离座' }))
  await card.findByText('已结束')
  fireEvent.click(card.getByText('查看结束原因'))
  expect(card.getByText('本人主动离座').closest('details')?.open).toBe(true)
  expect(card.queryByText(/CHECK_OUT/)).toBeNull()
})

test('北京时间当天已过的半小时选项不能用于查看或提交', async () => {
  vi.setSystemTime(new Date('2030-03-23T09:50:00+08:00'))
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const fetcher = vi.fn(mockFetch)
  vi.stubGlobal('fetch', fetcher)
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  expect(screen.getByRole<HTMLOptionElement>('option', { name: '09:30' }).disabled).toBe(true)
  const time = screen.getByRole<HTMLSelectElement>('combobox', { name: '开始时间' })
  expect(time.value).toBe('10:00')
  fireEvent.click(find)
  fireEvent.click(await screen.findByRole('button', { name: 'E-01，可预约' }))
  vi.setSystemTime(new Date('2030-03-23T10:01:00+08:00'))
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  expect(screen.getByRole('alert').textContent).toMatch(/开始时间已过/)
  expect(fetcher.mock.calls.some(([url, init]) => url === '/api/v1/bookings' && init?.method === 'POST')).toBe(false)
})

test('409 直接显示真实原因、网络失败重复点击共用幂等键、选择具体备选重查后换座换键', async () => {
  vi.setSystemTime(new Date('2030-03-19T09:50:00+08:00'))
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const keys: string[] = []
  let failNetwork!: (error: Error) => void
  const unavailable = new Promise<Response>((_, reject) => { failNetwork = reject })
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    if (url === '/api/v1/bookings' && init.method === 'POST') {
      keys.push(new Headers(init.headers).get('Idempotency-Key')!)
      if (keys.length === 1) return unavailable
    }
    return mockFetch(url, init)
  })
  vi.stubGlobal('fetch', fetcher)
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  fireEvent.click(find)
  fireEvent.click(await screen.findByRole('button', { name: 'E-01，可预约' }))
  const competitor = await mockFetch('/api/v1/auth/login', { method: 'POST', body: JSON.stringify({ username: 'student2', password: 'demo' }) })
  const { access_token } = await competitor.json()
  expect((await mockFetch('/api/v1/bookings', { method: 'POST', headers: { Authorization: `Bearer ${access_token}`,
    'Idempotency-Key': '01234567-89ab-7def-8901-23456789abcd' },
  body: JSON.stringify({ seat_id: 'seat_e1', slot_start: '2030-03-19T10:00:00+08:00', duration_minutes: 60 }) })).status).toBe(201)
  const submit = screen.getByRole('button', { name: '确认预约' })
  fireEvent.click(submit)
  fireEvent.click(submit)
  expect(keys).toHaveLength(1)
  failNetwork(new Error('测试网络中断'))
  await screen.findByRole('alert')
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  expect(await screen.findByText('该座位已被占用，请选择备选座位或重新选座。')).toBeTruthy()
  expect(screen.queryByText(/HTTP 409|SEAT_TAKEN/)).toBeNull()
  fireEvent.click(screen.getByRole('button', { name: '选择备选座位：东区 E-02' }))
  await waitFor(() => expect(fetcher.mock.calls.filter(([url]) => url.startsWith('/api/v1/zones/zn_east/seats'))).toHaveLength(2))
  expect((await screen.findByRole<HTMLButtonElement>('button', { name: 'E-01，已占用' })).disabled).toBe(true)
  expect(screen.getByRole<HTMLButtonElement>('button', { name: 'E-02，可预约' }).getAttribute('aria-pressed')).toBe('true')
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  await screen.findByRole('heading', { name: '预约已提交' })
  expect(keys).toHaveLength(3)
  expect(keys[0]).toMatch(/^[a-f0-9]{8}-[a-f0-9]{4}-7[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$/)
  expect(keys[1]).toBe(keys[0])
  expect(keys[2]).not.toBe(keys[0])
  const bookingRequests = fetcher.mock.calls.filter(([url, init]) => url === '/api/v1/bookings' && init.method === 'POST')
  expect(bookingRequests.at(-1)?.[1].body).toContain('"seat_id":"seat_e2"')
})

test.each([['BOOKED', '2030-04-02'], ['CLOSED', '2030-04-05'], ['missing', '2030-04-06']] as const)('具体备选重查为 %s 时不提前确认，提示失效并可重新选座（%s）', async (status, date) => {
  vi.setSystemTime(new Date(`${date}T09:50:00+08:00`))
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  let mapReads = 0
  let finish!: (response: Response) => void
  const recheck = new Promise<Response>((resolve) => { finish = resolve })
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    if (url.startsWith('/api/v1/zones/zn_east/seats') && ++mapReads === 2) return recheck
    if (url === '/api/v1/bookings' && init.method === 'POST' && JSON.parse(String(init.body)).seat_id === 'seat_e1') {
      return Response.json({ type: 'about:blank', title: '座位已占用', status: 409, code: 'SEAT_TAKEN', detail: '该座位刚被占用，请选择备选座位。', trace_id: 'conflict',
        alternatives: [{ id: 'seat_e2', label: 'E-02', zone: { id: 'zn_east', name: '东区' }, status: 'AVAILABLE' }] }, { status: 409 })
    }
    return mockFetch(url, init)
  })
  vi.stubGlobal('fetch', fetcher)
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  fireEvent.click(find)
  fireEvent.click(await screen.findByRole('button', { name: 'E-01，可预约' }))
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  fireEvent.click(await screen.findByRole('button', { name: '选择备选座位：东区 E-02' }))
  await waitFor(() => expect(mapReads).toBe(2))
  expect(screen.queryByRole('button', { name: '确认预约' })).toBeNull()
  expect(fetcher.mock.calls.filter(([url, init]) => url === '/api/v1/bookings' && init.method === 'POST')).toHaveLength(1)
  finish(Response.json({ zone: { id: 'zn_east', name: '东区' }, slot: { start: `${date}T10:00:00+08:00`, end: `${date}T11:00:00+08:00` }, quota: 1,
    seats: [{ id: 'seat_e1', label: 'E-01', status: 'BOOKED' }, ...(status === 'missing' ? [] : [{ id: 'seat_e2', label: 'E-02', status }])] }))
  expect(await screen.findByText('所选座位已不可用，请重新查看座位或选择其他座位。')).toBeTruthy()
  expect(screen.queryByRole('button', { name: '确认预约' })).toBeNull()
  expect(screen.queryByRole('button', { name: 'E-02，可预约' })).toBeNull()
  fireEvent.click(find)
  fireEvent.click(await screen.findByRole('button', { name: 'E-02，可预约' }))
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  expect(await screen.findByRole('heading', { name: '预约已提交' })).toBeTruthy()
  expect(mapReads).toBe(3)
  expect(fetcher.mock.calls.filter(([url, init]) => url === '/api/v1/bookings' && init.method === 'POST')).toHaveLength(2)
})

test('备选等待期间时段过期时不重查或提交，更换未来时段后可以预约', async () => {
  vi.setSystemTime(new Date('2030-04-03T09:50:00+08:00'))
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    if (url === '/api/v1/bookings' && init.method === 'POST' && JSON.parse(String(init.body)).seat_id === 'seat_e1') {
      return Response.json({ type: 'about:blank', title: '座位已占用', status: 409, code: 'SEAT_TAKEN', detail: '请重新选座。', trace_id: 'expired-alternative',
        alternatives: [{ id: 'seat_e2', label: 'E-02', zone: { id: 'zn_east', name: '东区' } }] }, { status: 409 })
    }
    return mockFetch(url, init)
  })
  vi.stubGlobal('fetch', fetcher)
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  fireEvent.click(find)
  fireEvent.click(await screen.findByRole('button', { name: 'E-01，可预约' }))
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  const alternative = await screen.findByRole('button', { name: '选择备选座位：东区 E-02' })
  const before = fetcher.mock.calls.length
  vi.setSystemTime(new Date('2030-04-03T10:00:01+08:00'))
  fireEvent.click(alternative)
  expect(screen.getByText('此备选时段已不可用，请重新查看座位。')).toBeTruthy()
  expect(fetcher.mock.calls).toHaveLength(before)
  fireEvent.change(screen.getByRole('combobox', { name: '开始时间' }), { target: { value: '11:00' } })
  fireEvent.click(find)
  fireEvent.click(await screen.findByRole('button', { name: 'E-02，可预约' }))
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  expect(await screen.findByRole('heading', { name: '预约已提交' })).toBeTruthy()
})

test('请求飞行中过期后不重放旧时段，选择未来时段可重新确认', async () => {
  vi.setSystemTime(new Date('2030-04-08T09:59:59+08:00'))
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  let finish!: (response: Response) => void
  const pending = new Promise<Response>((resolve) => { finish = resolve })
  const requests: RequestInit[] = []
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    if (url === '/api/v1/bookings' && init.method === 'POST') {
      requests.push(init)
      if (requests.length === 1) return pending
    }
    return mockFetch(url, init)
  })
  vi.stubGlobal('fetch', fetcher)
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  fireEvent.click(find)
  fireEvent.click(await screen.findByRole('button', { name: 'E-01，可预约' }))
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  expect(requests).toHaveLength(1)
  vi.setSystemTime(new Date('2030-04-08T10:00:01+08:00'))
  finish(Response.json({ type: 'about:blank', title: '未通过预约规则', status: 409, code: 'RULE_VIOLATION', detail: '预约开始时间已过。', trace_id: 'expired-secret',
    violations: [{ code: 'SLOT_EXPIRED', message: '请选择尚未开始的时段。' }] }, { status: 409, headers: { 'Content-Type': 'application/problem+json' } }))
  expect(await screen.findByText('该时段已开始，请选择之后的时段并重新查看座位。')).toBeTruthy()
  expect(screen.queryByText(/HTTP|RULE_VIOLATION|SLOT_EXPIRED|expired-secret/)).toBeNull()
  const confirm = screen.getByRole<HTMLButtonElement>('button', { name: '确认预约' })
  expect(confirm.disabled).toBe(true)
  fireEvent.click(confirm)
  expect(requests).toHaveLength(1)
  fireEvent.change(screen.getByRole('combobox', { name: '开始时间' }), { target: { value: '10:30' } })
  fireEvent.click(find)
  fireEvent.click(await screen.findByRole('button', { name: 'E-01，可预约' }))
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  expect(await screen.findByRole('heading', { name: '预约已提交' })).toBeTruthy()
  expect(requests).toHaveLength(2)
  expect(JSON.parse(String(requests[1].body)).slot_start).toBe('2030-04-08T10:30:00+08:00')
  expect(new Headers(requests[1].headers).get('Idempotency-Key')).not.toBe(new Headers(requests[0].headers).get('Idempotency-Key'))
})

test('备选重查被限流时不确认，用户重试读取后才能提交', async () => {
  vi.setSystemTime(new Date('2030-04-07T09:50:00+08:00'))
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  let mapReads = 0
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    if (url.startsWith('/api/v1/zones/zn_east/seats') && ++mapReads === 2) {
      return Response.json({ type: 'about:blank', title: 'Too Many Requests', status: 429, code: 'RATE_LIMITED', detail: '查询太频繁，请稍后重试。', trace_id: 'rate-limit-secret', retry_after_seconds: 1 }, { status: 429, headers: { 'Content-Type': 'application/problem+json', 'Retry-After': '1' } })
    }
    if (url === '/api/v1/bookings' && init.method === 'POST' && JSON.parse(String(init.body)).seat_id === 'seat_e1') {
      return Response.json({ type: 'about:blank', title: '座位已占用', status: 409, code: 'SEAT_TAKEN', detail: '请重新选座。', trace_id: 'conflict',
        alternatives: [{ id: 'seat_e2', label: 'E-02', zone: { id: 'zn_east', name: '东区' } }] }, { status: 409 })
    }
    return mockFetch(url, init)
  })
  vi.stubGlobal('fetch', fetcher)
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  fireEvent.click(find)
  fireEvent.click(await screen.findByRole('button', { name: 'E-01，可预约' }))
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  fireEvent.click(await screen.findByRole('button', { name: '选择备选座位：东区 E-02' }))
  expect(await screen.findByText('操作太频繁，请稍后重试。')).toBeTruthy()
  expect(screen.queryByRole('button', { name: '确认预约' })).toBeNull()
  expect(screen.queryByText(/HTTP|RATE_LIMITED|rate-limit-secret/)).toBeNull()
  expect(fetcher.mock.calls.filter(([url, init]) => url === '/api/v1/bookings' && init.method === 'POST')).toHaveLength(1)
  vi.setSystemTime(new Date('2030-04-07T09:50:01+08:00'))
  fireEvent.click(screen.getByRole('button', { name: '重试' }))
  fireEvent.click(await screen.findByRole('button', { name: '确认预约' }))
  expect(await screen.findByRole('heading', { name: '预约已提交' })).toBeTruthy()
  expect(mapReads).toBe(3)
  expect(fetcher.mock.calls.filter(([url, init]) => url === '/api/v1/bookings' && init.method === 'POST')).toHaveLength(2)
})

test('历史首次结果不可恢复只提示核对，不自动换键或伪造成功，手动重复请求仍保留原键', async () => {
  vi.setSystemTime(new Date('2030-04-09T09:50:00+08:00'))
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const keys: string[] = []
  let writes = 0
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    if (url === '/api/v1/bookings' && init.method === 'POST') {
      keys.push(new Headers(init.headers).get('Idempotency-Key')!)
      if (keys.length === 1) {
        expect((await mockFetch(url, init)).status).toBe(201)
        writes++
      }
      return Response.json({ type: 'about:blank', title: '首次结果不可恢复', status: 409, code: 'IDEMPOTENCY_RESULT_UNAVAILABLE', detail: '历史首次结果无法恢复。', trace_id: 'legacy-secret' }, { status: 409, headers: { 'Content-Type': 'application/problem+json' } })
    }
    return mockFetch(url, init)
  })
  vi.stubGlobal('fetch', fetcher)
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  fireEvent.click(find)
  fireEvent.click(await screen.findByRole('button', { name: 'E-01，可预约' }))
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  expect(await screen.findByText('请查看对应记录确认操作结果，或联系管理员协助查询。')).toBeTruthy()
  expect(screen.getByText('暂时无法确认原操作结果。')).toBeTruthy()
  expect(screen.queryByRole('heading', { name: '预约已提交' })).toBeNull()
  expect(screen.queryByText(/HTTP|IDEMPOTENCY_RESULT_UNAVAILABLE|legacy-secret|后重试|后再操作/)).toBeNull()
  expect(keys).toHaveLength(1)
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  await waitFor(() => expect(screen.getByRole<HTMLButtonElement>('button', { name: '确认预约' }).disabled).toBe(false))
  expect(keys).toHaveLength(2)
  expect(keys[1]).toBe(keys[0])
  expect(writes).toBe(1)
  for (const result of fetcher.mock.results) {
    const response = await result.value
    if (response.status === 409) expect(response.headers.has('Idempotent-Replay')).toBe(false)
  }
  fireEvent.click(screen.getByRole('link', { name: '我的预约' }))
  expect(await screen.findByText('将于 10:00 开放签到')).toBeTruthy()
})

test('预约限流使用可读提示，稍后手动重试复用幂等键并成功', async () => {
  vi.setSystemTime(new Date('2030-04-04T09:50:00+08:00'))
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const keys: string[] = []
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    if (url === '/api/v1/bookings' && init.method === 'POST') {
      keys.push(new Headers(init.headers).get('Idempotency-Key')!)
      if (keys.length === 1) return Response.json({ type: 'about:blank', title: 'Too Many Requests', status: 429, code: 'RATE_LIMITED', detail: '操作太频繁，请稍后重试。', trace_id: 'rate-limit-secret', retry_after_seconds: 2 }, { status: 429, headers: { 'Content-Type': 'application/problem+json', 'Retry-After': '2' } })
    }
    return mockFetch(url, init)
  })
  vi.stubGlobal('fetch', fetcher)
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  fireEvent.click(find)
  fireEvent.click(await screen.findByRole('button', { name: 'E-01，可预约' }))
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  expect(await screen.findByText('操作太频繁，请稍后重试。')).toBeTruthy()
  expect(screen.getByText('请在 2 秒后重试。')).toBeTruthy()
  expect(screen.queryByText(/HTTP|RATE_LIMITED|rate-limit-secret|Too Many Requests/)).toBeNull()
  expect(keys).toHaveLength(1)
  vi.setSystemTime(new Date('2030-04-04T09:50:02+08:00'))
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  expect(await screen.findByRole('heading', { name: '预约已提交' })).toBeTruthy()
  expect(keys).toHaveLength(2)
  expect(keys[1]).toBe(keys[0])
})

test('取消选择保留查询结果，再次选择使用新座位', async () => {
  vi.setSystemTime(new Date('2030-03-20T09:50:00+08:00'))
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'true')
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  fireEvent.click(find)
  const first = await screen.findByRole('button', { name: 'E-01，可预约' })
  fireEvent.click(first)
  expect(first.getAttribute('aria-pressed')).toBe('true')
  fireEvent.click(screen.getByRole('button', { name: '取消选择' }))
  expect(first.getAttribute('aria-pressed')).toBe('false')
  expect(screen.queryByRole('heading', { name: '确认预约信息' })).toBeNull()
  fireEvent.click(screen.getByRole('button', { name: 'E-02，可预约' }))
  const confirmation = within(screen.getByRole('region', { name: '确认预约信息' }))
  expect(confirmation.getByText('E-02')).toBeTruthy()
  expect(confirmation.getByText('2030-03-20')).toBeTruthy()
  expect(confirmation.getByText('开始时间').nextElementSibling?.textContent).toBe('10:00')
  expect(confirmation.getByText('结束时间').nextElementSibling?.textContent).toBe('11:00')
})

test('没有可用结束时间时提示调整并保持确认页可用', async () => {
  vi.setSystemTime(new Date('2030-03-21T09:50:00+08:00'))
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    if (url.startsWith('/api/v1/zones?')) return Response.json({ items: [{ id: 'east', name: '东区', open_from: '09:00', open_to: '10:10' }] })
    return mockFetch(url, init)
  })
  vi.stubGlobal('fetch', fetcher)
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  await waitFor(() => expect(screen.getByRole<HTMLSelectElement>('combobox', { name: '结束时间' }).value).toBe(''))
  expect(screen.getByRole('option', { name: '暂无可用结束时间' })).toBeTruthy()
  fireEvent.click(find)
  expect(screen.getByRole('alert').textContent).toMatch(/结束时间/)
  expect(fetcher.mock.calls.some(([url]) => /\/seats/.test(url))).toBe(false)
})
test('策略上限短于常规时长时默认取最晚有效结束时间并提交对应时长', async () => {
  vi.setSystemTime(new Date('2030-05-12T09:50:00+08:00'))
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    if (url === '/api/v1/policies/current') return Response.json({ policy_version: 4, public_params: { max_booking_minutes: { single: 30, daily: 480 } } })
    if (url.startsWith('/api/v1/zones?')) return Response.json({ items: [{ id: 'zn_east', name: '东区', open_from: '08:00', open_to: '22:00' }] })
    return mockFetch(url, init)
  })
  vi.stubGlobal('fetch', fetcher)
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  const end = screen.getByRole<HTMLSelectElement>('combobox', { name: '结束时间' })
  await waitFor(() => expect(end.value).toBe('10:30'))
  expect(within(end).getAllByRole('option').map((item) => item.textContent)).toEqual(['10:30'])
  fireEvent.click(find)
  fireEvent.click(await screen.findByRole('button', { name: 'E-01，可预约' }))
  const seatCall = fetcher.mock.calls.find(([url]) => url.startsWith('/api/v1/zones/zn_east/seats'))
  expect(seatCall?.[0]).toContain('duration_minutes=30')
  const confirmation = within(screen.getByRole('region', { name: '确认预约信息' }))
  expect(confirmation.getByText('开始时间').nextElementSibling?.textContent).toBe('10:00')
  expect(confirmation.getByText('结束时间').nextElementSibling?.textContent).toBe('10:30')
  expect(confirmation.getByText('时长').nextElementSibling?.textContent).toBe('30 分钟')
})

test('区域开放时间限制开始与结束选项，常规结束时间不合法时取最晚结束', async () => {
  vi.setSystemTime(new Date('2030-05-13T08:50:00+08:00'))
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    if (url.startsWith('/api/v1/zones?')) return Response.json({ items: [{ id: 'zn_east', name: '东区', open_from: '09:10', open_to: '11:00' }] })
    return mockFetch(url, init)
  })
  vi.stubGlobal('fetch', fetcher)
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  const start = screen.getByRole<HTMLSelectElement>('combobox', { name: '开始时间' })
  const end = screen.getByRole<HTMLSelectElement>('combobox', { name: '结束时间' })
  await waitFor(() => expect(end.value).toBe('11:00'))
  expect(within(start).getByRole<HTMLOptionElement>('option', { name: '09:00' }).disabled).toBe(true)
  expect(within(start).getByRole<HTMLOptionElement>('option', { name: '11:00' }).disabled).toBe(true)
  expect(within(start).getByRole<HTMLOptionElement>('option', { name: '10:30' }).disabled).toBe(false)
  expect(within(end).getAllByRole('option').map((item) => item.textContent)).toEqual(['10:30', '11:00'])
  fireEvent.change(start, { target: { value: '10:30' } })
  await waitFor(() => expect(end.value).toBe('11:00'))
  expect(within(end).getAllByRole('option').map((item) => item.textContent)).toEqual(['11:00'])
})

test('结束时间按所选时段换算时长提交', async () => {
  vi.setSystemTime(new Date('2030-05-10T09:50:00+08:00'))
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const writes: { seat_id: string; slot_start: string; duration_minutes: number }[] = []
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    if (url === '/api/v1/policies/current') return Response.json({ policy_version: 7, public_params: { grace_period_minutes: 15, max_booking_minutes: { single: 120, daily: 480 } } })
    if (url.startsWith('/api/v1/zones?')) return Response.json({ items: [{ id: 'zn_east', name: '东区', open_from: '08:00', open_to: '12:30' }] })
    if (url === '/api/v1/bookings' && init.method === 'POST') {
      const body = JSON.parse(String(init.body))
      writes.push(body)
      return Response.json({ id: 'booking-1', zone: { id: 'zn_east', name: '东区' }, seat: { id: body.seat_id, label: 'E-01' },
        slot: { start: body.slot_start, end: '2030-05-10T12:00:00+08:00' }, state: 'PENDING_CHECKIN', policy_version: 7,
        actions: { can_check_in: true, can_away: false, can_release: false, can_cancel: true } }, { status: 201 })
    }
    return mockFetch(url, init)
  })
  vi.stubGlobal('fetch', fetcher)
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  const end = screen.getByRole<HTMLSelectElement>('combobox', { name: '结束时间' })
  await waitFor(() => expect(end.value).toBe('11:00'))
  expect(within(end).getAllByRole('option').map((item) => item.textContent)).toEqual(['10:30', '11:00', '11:30', '12:00'])
  fireEvent.change(end, { target: { value: '12:00' } })
  fireEvent.click(find)
  fireEvent.click(await screen.findByRole('button', { name: 'E-01，可预约' }))
  const seatCall = fetcher.mock.calls.find(([url]) => url.startsWith('/api/v1/zones/zn_east/seats'))
  expect(seatCall?.[0]).toContain('duration_minutes=120')
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  await screen.findByRole('heading', { name: '预约已提交' })
  expect(writes).toEqual([{ seat_id: 'seat_e1', slot_start: '2030-05-10T10:00:00+08:00', duration_minutes: 120 }])
})

test('图例与平面图圆点状态一致，选中后确认信息分字段展示且不含间隔点', async () => {
  vi.setSystemTime(new Date('2030-05-11T09:50:00+08:00'))
  vi.stubEnv('DEV', true)
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const NativeURL = URL
  vi.stubGlobal('URL', class extends NativeURL {
    static createObjectURL = () => 'blob:student-map'
    static revokeObjectURL = vi.fn()
  })
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    if (url.startsWith('/api/v1/zones/zn_east/seats')) return Response.json({ zone: { id: 'zn_east', name: '东区' },
      slot: { start: '2030-05-11T10:00:00+08:00', end: '2030-05-11T11:00:00+08:00' }, quota: 1,
      seats: [{ id: 'seat_e1', label: 'E-01', status: 'AVAILABLE' }, { id: 'seat_e2', label: 'E-02', status: 'BOOKED' },
        { id: 'seat_e3', label: 'E-03', status: 'CLOSED' }] })
    if (url.endsWith('/zones/zn_east/layout')) return Response.json({ version: 2, image: { width: 400, height: 300, media_type: 'image/png' }, seats: [
      { id: 'seat_e1', label: 'E-01', status: 'ACTIVE', x: 0.2, y: 0.5 }, { id: 'seat_e2', label: 'E-02', status: 'ACTIVE', x: 0.5, y: 0.5 },
      { id: 'seat_e3', label: 'E-03', status: 'DISABLED', x: 0.8, y: 0.5 }] })
    if (url.startsWith('/api/v1/zones/zn_east/layout/image')) return new Response(new Uint8Array([1]), { headers: { 'Content-Type': 'image/png' } })
    return mockFetch(url, init)
  })
  vi.stubGlobal('fetch', fetcher)
  writeSession(await apiPost('/auth/login', { username: 'student', password: 'demo' }, {}))
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  const legend = screen.getByRole('list', { name: '座位状态图例' })
  const items = within(legend).getAllByRole('listitem')
  expect(items.map((item) => item.textContent)).toEqual(['可预约', '已占用', '已选', '暂不可用'])
  expect(items.map((item) => item.querySelector('.sw-seat-swatch')?.getAttribute('data-state'))).toEqual(['available', 'occupied', 'selected', 'unavailable'])
  fireEvent.click(find)
  await screen.findByRole('region', { name: '座位平面图' })
  const available = await screen.findByRole('button', { name: 'E-01，可预约' })
  expect(available.className).toBe('sw-seat-marker')
  expect(available.textContent).toBe('')
  expect(available.getAttribute('data-label')).toBe('E-01')
  expect(available.getAttribute('data-state')).toBe('available')
  expect(available.getAttribute('title')).toBe('E-01，可预约')
  const occupied = screen.getByRole<HTMLButtonElement>('button', { name: 'E-02，已占用' })
  expect(occupied.getAttribute('data-state')).toBe('occupied')
  expect(occupied.disabled).toBe(true)
  const unavailable = screen.getByRole<HTMLButtonElement>('button', { name: 'E-03，暂不可用' })
  expect(unavailable.getAttribute('data-state')).toBe('unavailable')
  expect(unavailable.disabled).toBe(true)
  fireEvent.click(available)
  expect(available.getAttribute('data-state')).toBe('selected')
  expect(available.getAttribute('aria-pressed')).toBe('true')
  const confirmation = within(screen.getByRole('region', { name: '确认预约信息' }))
  expect(confirmation.getByText('区域').nextElementSibling?.textContent).toBe('东区')
  expect(confirmation.getByText('座位').nextElementSibling?.textContent).toBe('E-01')
  expect(confirmation.getByText('日期').nextElementSibling?.textContent).toBe('2030-05-11')
  expect(confirmation.getByText('开始时间').nextElementSibling?.textContent).toBe('10:00')
  expect(confirmation.getByText('结束时间').nextElementSibling?.textContent).toBe('11:00')
  expect(screen.getByRole('region', { name: '确认预约信息' }).textContent).not.toContain('·')
  vi.stubGlobal('URL', NativeURL)
})


test.each([[true, -7, 12], [false, 0, 12], [true, 3, 12], [true, -9, 13]] as const)('跨日成功卡片按北京时间显示截止时间（存在：%s，分值：%s，预约政策：%s）', async (hasDeadline, delta, bookingVersion) => {
  vi.setSystemTime(new Date('2030-03-25T20:50:00+08:00'))
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  const identity = { role: 'STUDENT' as const, access_token: 'token', expires_at: '2030-03-26T06:00:00+08:00', user: { id: 'student', display_name: '学生', credit_score: 100 } }
  writeSession(identity)
  vi.stubGlobal('fetch', async (url: string) => {
    if (url.startsWith('/api/v1/zones?')) return Response.json({ items: [{ id: 'night', name: '夜读区', open_from: '00:00', open_to: '23:59', seat_total: 1, seat_available: 1 }] })
    if (url.startsWith('/api/v1/zones/night/seats')) return Response.json({ seats: [{ id: 'night-01', label: 'N-01', status: 'AVAILABLE' }] })
    if (url === '/api/v1/policies/current') return Response.json({ policy_version: 12, public_params: { grace_period_minutes: hasDeadline ? 30 : 0, credit_rule_deltas: { R_NO_SHOW: delta } } })
    return Response.json({ id: 'night-booking', zone: { id: 'night', name: '夜读区' }, seat: { id: 'night-01', label: 'N-01' },
      slot: { start: '2030-03-25T23:30:00+08:00', end: '2030-03-26T00:30:00+08:00' }, state: 'PENDING_CHECKIN', policy_version: bookingVersion,
      ...(hasDeadline ? { check_in_deadline: '2030-03-25T16:00:00Z' } : {}),
      actions: { can_check_in: true, can_away: false, can_release: false, can_cancel: true },
    }, { status: 201 })
  })
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  fireEvent.change(screen.getByRole('combobox', { name: '开始时间' }), { target: { value: '23:00' } })
  await waitFor(() => expect(screen.getByRole<HTMLSelectElement>('combobox', { name: '结束时间' }).value).toBe('23:30'))
  fireEvent.click(find)
  fireEvent.click(await screen.findByRole('button', { name: 'N-01，可预约' }))
  const confirmation = within(screen.getByRole('region', { name: '确认预约信息' }))
  expect(confirmation.getByText('开始时间').nextElementSibling?.textContent).toBe('23:00')
  expect(confirmation.getByText('结束时间').nextElementSibling?.textContent).toBe('23:30')
  expect(await screen.findByText(`请在预约开始后 ${hasDeadline ? 30 : 0} 分钟内到达座位完成签到；逾期记爽约（${delta} 分）并自动释放座位。`)).toBeTruthy()
  fireEvent.click(screen.getByRole('button', { name: '确认预约' }))
  const success = within(await screen.findByRole('heading', { name: '预约已提交' }).then((heading) => heading.closest('section')!))
  expect(success.getByText('夜读区')).toBeTruthy()
  expect(success.getByText('N-01')).toBeTruthy()
  expect(success.getByText('2030-03-25')).toBeTruthy()
  expect(success.getByText('开始时间').nextElementSibling?.textContent).toBe('23:30')
  expect(success.getByText('结束时间').nextElementSibling?.textContent).toBe('2030-03-26 00:30')
  expect(screen.getByText(hasDeadline ? /请于 次日 00:00 前到达座位完成签到（窗口 23:30–次日 00:00）/ : /请在预约开始后 0 分钟内到达座位完成签到/)).toBeTruthy()
  if (bookingVersion === 12) expect(screen.getByText(new RegExp(`逾期未签到将自动释放座位并记爽约（${delta} 分）`))).toBeTruthy()
  else {
    expect(screen.getByText(/逾期未签到将自动释放座位并按当时生效的爽约规则计分/)).toBeTruthy()
    expect(screen.queryByText(new RegExp(`爽约（${delta} 分）`))).toBeNull()
  }
  expect(screen.queryByText(/扣分|扣减信用分/)).toBeNull()
})


test('满员时可加入候补，提交当前区域时段并显示结果入口', async () => {
  vi.setSystemTime(new Date('2030-03-29T09:50:00+08:00'))
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  writeSession({ access_token: 'waitlist-join', role: 'STUDENT', expires_at: '2030-03-29T12:00:00+08:00', user: { id: 'student', display_name: '学生', credit_score: 100 } })
  let joins = 0
  vi.stubGlobal('fetch', async (url: string, init?: RequestInit) => {
    if (url === '/api/v1/policies/current') return Response.json({ type: 'about:blank', status: 503, code: 'SERVICE_UNAVAILABLE', title: '暂不可用' }, { status: 503 })
    if (url.startsWith('/api/v1/zones?')) return Response.json({ items: [{ id: 'east', name: '东区' }] })
    if (url.startsWith('/api/v1/zones/east/seats')) return Response.json({
      zone: { id: 'east', name: '东区' },
      slot: { start: '2030-03-29T10:00:00+08:00', end: '2030-03-29T11:00:00+08:00' }, quota: 1,
      seats: [{ id: 'e1', label: 'E-01', status: 'BOOKED' }],
    })
    if (url === '/api/v1/waitlist' && init?.method === 'POST') {
      joins++
      expect(new Headers(init.headers).get('Idempotency-Key')).toBeTruthy()
      expect(JSON.parse(String(init.body))).toMatchObject({ zone_id: 'east', duration_minutes: 60 })
      return Response.json({
        id: 'wl_new', zone: { id: 'east', name: '东区' },
        slot: { start: '2030-03-29T10:00:00+08:00', end: '2030-03-29T11:00:00+08:00' }, priority: 1,
        enqueued_at: '2030-03-29T09:50:00+08:00', status: 'WAITING',
      })
    }
    throw new Error(`unexpected ${init?.method} ${url}`)
  })
  renderStudent()
  fireEvent.click(await screen.findByRole('button', { name: '查看座位' }))
  fireEvent.click(await screen.findByRole('button', { name: '加入候补' }))
  expect(await screen.findByText(/已加入候补，有座位释放时会按信用优先顺序通知你。/)).toBeTruthy()
  expect(screen.getByRole('link', { name: '查看我的候补' }).getAttribute('href')).toBe('/student/bookings')
  expect(joins).toBe(1)
  expect(screen.queryByRole('button', { name: '加入候补' })).toBeNull()
})

test('确认页在策略加载和失败时不编造宽限期与分值', async () => {
  vi.setSystemTime(new Date('2030-03-29T09:50:00+08:00'))
  vi.stubEnv('VITE_SEATWISE_MOCK', 'false')
  writeSession({ access_token: 'policy-unavailable', role: 'STUDENT', expires_at: '2030-03-29T12:00:00+08:00', user: { id: 'student', display_name: '学生', credit_score: 100 } })
  let finish!: (value: Response) => void
  const policy = new Promise<Response>((resolve) => { finish = resolve })
  vi.stubGlobal('fetch', async (url: string) => url === '/api/v1/policies/current' ? policy
    : url.startsWith('/api/v1/zones?') ? Response.json({ items: [{ id: 'east', name: '东区' }] })
      : Response.json({ seats: [{ id: 'east-01', label: 'E-01', status: 'AVAILABLE' }] }))
  renderStudent()
  const find = screen.getByRole<HTMLButtonElement>('button', { name: '查看座位' })
  await waitFor(() => expect(find.disabled).toBe(false))
  fireEvent.click(find)
  fireEvent.click(await screen.findByRole('button', { name: 'E-01，可预约' }))
  const confirmation = within(screen.getByRole('region', { name: '确认预约信息' }))
  expect(confirmation.getByText('正在读取签到与计分规则…')).toBeTruthy()
  expect(confirmation.getByText(/按当时生效的爽约规则计分/)).toBeTruthy()
  expect(confirmation.queryByText(/开始后 15 分钟|爽约（-5 分）/)).toBeNull()
  finish(Response.json({ type: 'about:blank', title: '策略暂不可用', status: 503, code: 'INTERNAL_ERROR', detail: '暂时无法读取当前规则。', trace_id: 'policy-failed' }, { status: 503, headers: { 'Content-Type': 'application/problem+json' } }))
  await confirmation.findByText('服务暂时不可用，请稍后重试。')
  expect(confirmation.getByRole('button', { name: '重试' })).toBeTruthy()
  expect(confirmation.queryByText(/开始后 15 分钟|爽约（-5 分）/)).toBeNull()
})
