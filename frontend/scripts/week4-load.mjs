import { performance } from 'node:perf_hooks'

const base = new URL(process.env.SEATWISE_BASE_URL ?? 'http://localhost:8080')
const url = new URL(process.env.SEATWISE_LOAD_PATH ?? '/api/v1/zones', base)
const token = process.env.SEATWISE_TOKEN?.trim()
const seconds = Number(process.env.SEATWISE_LOAD_SECONDS ?? 30)
if (!['http:', 'https:'].includes(base.protocol) || url.origin !== base.origin || !url.pathname.startsWith('/api/v1/') ||
  url.username || url.password || !token || /[\r\n]/.test(token) || !Number.isSafeInteger(seconds) || seconds < 1 || seconds > 300) {
  throw new Error('需要同源 /api/v1/ 读取路径、SEATWISE_TOKEN 及 1–300 秒的 SEATWISE_LOAD_SECONDS。仅在获准的测试环境运行。')
}
const latencies = []
let failures = 0
const started = performance.now()
// 固定到达率，不等待上一个请求完成，避免把慢服务测成低负载。
await Promise.all(Array.from({ length: seconds * 20 }, (_, index) => new Promise((resolve) => {
  setTimeout(async () => {
    const begin = performance.now()
    try {
      const response = await fetch(url, { headers: { Authorization: `Bearer ${token}` }, signal: AbortSignal.timeout(5_000), redirect: 'error' })
      await response.arrayBuffer()
      if (!response.ok) failures++
    } catch {
      failures++
    } finally {
      latencies.push(performance.now() - begin)
      resolve()
    }
  }, Math.max(0, started + index * 50 - performance.now()))
})))
latencies.sort((a, b) => a - b)
const percentile = (p) => latencies[Math.ceil(latencies.length * p) - 1]
const p95 = percentile(0.95)
const p99 = percentile(0.99)
const passed = failures === 0 && p95 <= 300 && p99 <= 800
console.log(JSON.stringify({ requests: latencies.length, target_rps: 20, seconds, failures, p95_ms: Number(p95.toFixed(2)), p99_ms: Number(p99.toFixed(2)), passed }, null, 2))
process.exitCode = passed ? 0 : 1
