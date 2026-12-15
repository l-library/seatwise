import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { createServer } from 'node:http'
import { test } from 'node:test'

async function run(env) {
  const child = spawn(process.execPath, [new URL('./week4-load.mjs', import.meta.url).pathname], { env: { ...process.env, ...env } })
  let stdout = ''
  let stderr = ''
  child.stdout.on('data', (data) => { stdout += data })
  child.stderr.on('data', (data) => { stderr += data })
  const code = await new Promise((resolve, reject) => { child.once('close', resolve); child.once('error', reject) })
  return { code, stdout, stderr }
}
for (const status of [200, 503]) {
  test(`20 req/s 统计所有 HTTP ${status} 响应，保留认证且不输出 token`, async () => {
    let requests = 0
    const server = createServer((request, response) => {
      requests++
      assert.equal(request.headers.authorization, 'Bearer fixture-only-token')
      assert.equal(request.method, 'GET')
      response.writeHead(status, { 'Content-Type': 'application/json' }).end('{}')
    })
    await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
    try {
      const result = await run({ SEATWISE_BASE_URL: `http://127.0.0.1:${server.address().port}`, SEATWISE_LOAD_PATH: '/api/v1/zones', SEATWISE_TOKEN: 'fixture-only-token', SEATWISE_LOAD_SECONDS: '1' })
      const summary = JSON.parse(result.stdout)
      assert.equal(requests, 20)
      assert.equal(summary.requests, 20)
      assert.equal(summary.failures, status === 200 ? 0 : 20)
      assert.equal(result.code, status === 200 ? 0 : 1)
      assert.ok(!result.stdout.includes('fixture-only-token'))
    } finally { await new Promise((resolve) => server.close(resolve)) }
  })
}
test('禁止跨源路径，缺认证时不发起请求', async () => {
  const result = await run({ SEATWISE_LOAD_PATH: 'https://other.example/api/v1/zones', SEATWISE_TOKEN: '' })
  assert.equal(result.code, 1)
  assert.match(result.stderr, /需要同源/)
})
