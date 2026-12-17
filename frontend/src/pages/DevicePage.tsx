import { Clock3, LogOut, MapPin, QrCode, RefreshCw, ScanLine, ShieldCheck } from 'lucide-react'
import { toDataURL } from 'qrcode'
import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react'
import { Link } from 'react-router'
import { ApiError, apiPost } from '../api/client'
import type { components } from '../api/schema'
import { clearDeviceSession, deviceOptions, readDeviceExpiredNotice, useDeviceSession, writeDeviceSession, type DeviceSession } from '../device/session'
import Brand from './Brand'

type DeviceQrToken = components['schemas']['DeviceQrToken']

function deviceLoginError(error: unknown): string {
  if (error instanceof ApiError) {
    if (error.status === 401) return '设备代码或密钥不正确。'
    if (error.status === 423) return '登录失败次数过多，设备已临时锁定，请稍后重试。'
    if (error.status === 429) return '操作过于频繁，请稍后重试。'
    if (error.status === 400) return '请填写完整的设备代码和密钥。'
  }
  return '设备登录失败，请稍后重试。'
}

function DeviceLogin() {
  const [expired] = useState(() => readDeviceExpiredNotice())
  const [validation, setValidation] = useState('')
  const [error, setError] = useState('')
  const [pending, setPending] = useState(false)
  const controllerRef = useRef<AbortController | null>(null)

  useEffect(() => () => { controllerRef.current?.abort() }, [])

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (pending) return
    const data = new FormData(event.currentTarget)
    const deviceCode = data.get('device_code')
    const secret = data.get('secret')
    if (typeof deviceCode !== 'string' || !deviceCode.trim() || typeof secret !== 'string' || !secret) {
      setValidation('请输入设备代码和密钥。')
      return
    }
    const controller = new AbortController()
    controllerRef.current = controller
    setPending(true)
    setError('')
    try {
      const session = await apiPost('/device/auth/login', { device_code: deviceCode.trim(), secret }, { signal: controller.signal })
      controller.signal.throwIfAborted()
      writeDeviceSession(session)
    } catch (cause) {
      if (!controller.signal.aborted) setError(deviceLoginError(cause))
    } finally {
      if (controllerRef.current === controller) controllerRef.current = null
      if (!controller.signal.aborted) setPending(false)
    }
  }

  return <main className="min-h-svh bg-canvas px-3 py-6 sm:flex sm:items-center sm:justify-center sm:px-6 sm:py-10">
    <div className="mx-auto w-full min-w-0 max-w-md space-y-5">
      <header className="flex items-center justify-between gap-3 text-heading">
        <Brand />
        <span className="inline-flex items-center gap-1.5 text-xs font-medium sw-muted"><ShieldCheck aria-hidden="true" size={17} />设备终端</span>
      </header>
      <section className="sw-card">
        <div className="space-y-1">
          <h1 className="flex items-center gap-2 text-xl font-bold text-heading"><QrCode aria-hidden="true" size={24} />签到设备</h1>
          <p className="sw-muted text-sm">登录后为绑定区域显示签到二维码。</p>
        </div>
        {expired && <p className="sw-error" role="status">设备登录已过期，请重新登录。</p>}
        <form className="space-y-4" onSubmit={submit} onChange={() => { setValidation(''); setError('') }}>
          <fieldset className="space-y-4" disabled={pending}>
            <label className="sw-field">设备代码
              <span className="sw-input-wrap">
                <ScanLine aria-hidden="true" />
                <input name="device_code" placeholder="请输入设备代码" autoComplete="username" maxLength={64} required />
              </span>
            </label>
            <label className="sw-field">设备密钥
              <span className="sw-input-wrap">
                <ShieldCheck aria-hidden="true" />
                <input name="secret" type="password" placeholder="请输入设备密钥" autoComplete="current-password" maxLength={200} required />
              </span>
            </label>
            <button type="submit" className="sw-primary min-h-12 w-full">{pending ? '登录中…' : '登录设备'}</button>
          </fieldset>
          {validation && <p className="sw-error" role="alert">{validation}</p>}
          {error && <p className="sw-error" role="alert">{error}</p>}
        </form>
      </section>
      <p className="text-center text-sm"><Link className="sw-link" to="/login">返回账号登录</Link></p>
    </div>
  </main>
}

function DeviceTerminal({ session }: { session: DeviceSession }) {
  const [qr, setQr] = useState<DeviceQrToken | null>(null)
  const [qrImage, setQrImage] = useState<string>()
  const [imageFailed, setImageFailed] = useState(false)
  const [qrPending, setQrPending] = useState(false)
  const [qrError, setQrError] = useState(false)
  const [now, setNow] = useState(() => Date.now())
  const requestRef = useRef<AbortController | null>(null)
  const autoRefreshTokenRef = useRef<string | null>(null)

  const refreshQr = useCallback(async () => {
    if (requestRef.current) return
    const controller = new AbortController()
    requestRef.current = controller
    setQrPending(true)
    setQrError(false)
    try {
      const next = await apiPost('/device/qr-token', undefined, deviceOptions(controller.signal))
      if (controller.signal.aborted) return
      autoRefreshTokenRef.current = null
      setNow(Date.now())
      setQr(next)
    } catch (cause) {
      if (!controller.signal.aborted && !(cause instanceof ApiError && cause.status === 401)) setQrError(true)
    } finally {
      if (requestRef.current === controller) requestRef.current = null
      if (!controller.signal.aborted) setQrPending(false)
    }
  }, [])

  useEffect(() => {
    void refreshQr()
    return () => { requestRef.current?.abort(); requestRef.current = null }
  }, [refreshQr, session.device_token])

  useEffect(() => {
    const timer = window.setInterval(() => setNow(Date.now()), 1_000)
    return () => window.clearInterval(timer)
  }, [])

  useEffect(() => {
    if (!qr) { setQrImage(undefined); setImageFailed(false); return }
    let active = true
    setQrImage(undefined)
    setImageFailed(false)
    void toDataURL(qr.qr_token, { width: 480, margin: 2, errorCorrectionLevel: 'M' }).then(
      (url) => { if (active) setQrImage(url) },
      () => { if (active) { setQrImage(undefined); setImageFailed(true) } },
    )
    return () => { active = false }
  }, [qr])

  useEffect(() => {
    if (!qr || qrPending) return
    const remainingMs = Date.parse(qr.expires_at) - now
    if (remainingMs > 0 && remainingMs <= 5_000 && autoRefreshTokenRef.current !== qr.qr_token) {
      autoRefreshTokenRef.current = qr.qr_token
      void refreshQr()
    }
  }, [qr, now, qrPending, refreshQr])

  function logout() {
    void (async () => {
      try {
        await apiPost('/device/auth/logout', undefined, deviceOptions(AbortSignal.timeout(5_000)))
      } catch { /* Local device access is cleared even when the server session already expired. */ }
      clearDeviceSession()
    })()
  }

  const remaining = qr ? Math.max(0, Math.ceil((Date.parse(qr.expires_at) - now) / 1_000)) : 0
  const zone = qr?.zone ?? session.device.zone

  return <main className="min-h-svh bg-canvas px-3 py-5 sm:px-6 sm:py-8">
    <div className="mx-auto w-full min-w-0 max-w-lg space-y-5">
      <header className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex min-w-0 items-center gap-2 text-heading"><Brand /><span className="rounded-full bg-brand-soft px-2.5 py-0.5 text-xs font-medium text-blue-800">签到设备</span></div>
        <button type="button" className="sw-button min-h-11" onClick={logout}><LogOut aria-hidden="true" size={18} />退出设备</button>
      </header>
      <section className="sw-card">
        <div className="flex flex-wrap items-start justify-between gap-3">
          <div className="min-w-0 space-y-1">
            <h1 className="flex items-center gap-2 text-xl font-bold text-heading"><MapPin aria-hidden="true" size={22} className="shrink-0" /><span className="break-words">{zone.name}</span></h1>
            <p className="sw-muted text-sm break-all">设备代码：{session.device.device_code}</p>
          </div>
          <span className="inline-flex items-center gap-1.5 rounded-full bg-brand-soft px-3 py-1 text-xs font-medium text-blue-800"><ShieldCheck aria-hidden="true" size={16} />已绑定区域</span>
        </div>
        <div className="flex flex-col items-center gap-4 rounded-xl border border-line bg-code p-4">
          <div className="flex aspect-square w-full max-w-72 items-center justify-center overflow-hidden rounded-xl border border-line bg-white p-3">
            {qrImage && !imageFailed
              ? <img className="size-full object-contain" src={qrImage} alt={`${zone.name} 签到二维码`} />
              : <p className="px-4 text-center text-sm text-slate-700" role="status">{imageFailed ? '二维码图片生成失败，请点击刷新重试。' : qrPending || qr ? '正在生成二维码…' : '正在获取签到二维码…'}</p>}
          </div>
          {qr ? <div className="w-full space-y-2 text-center" aria-label="二维码有效期">
            <p className="inline-flex items-center gap-1.5 text-sm font-medium text-heading"><Clock3 aria-hidden="true" size={18} />{remaining > 0 ? `${remaining} 秒后自动刷新` : '二维码已过期'}</p>
            <p className="text-xs sw-muted">{remaining > 0 ? '请使用学生端“扫码签到”扫描此二维码。' : '请点击“刷新二维码”重新生成。'}</p>
          </div> : <p className="text-sm sw-muted" role="status">{qrPending ? '正在获取签到二维码…' : '尚未获取签到二维码。'}</p>}
          {qrError && <p className="sw-error w-full text-center" role="alert">{qr ? '二维码刷新失败，请稍后重试。' : '二维码获取失败，请稍后重试。'}</p>}
          <button type="button" className="sw-primary min-h-12 w-full sm:w-auto" disabled={qrPending} onClick={() => { void refreshQr() }}><RefreshCw aria-hidden="true" size={18} className={qrPending ? 'animate-spin' : undefined} />{qrPending ? '刷新中…' : '刷新二维码'}</button>
        </div>
      </section>
      <p className="text-center text-xs sw-muted">学生扫描二维码后，在自己的预约页面完成签到。</p>
    </div>
  </main>
}

export default function DevicePage() {
  const session = useDeviceSession()
  return session ? <DeviceTerminal session={session} /> : <DeviceLogin />
}
