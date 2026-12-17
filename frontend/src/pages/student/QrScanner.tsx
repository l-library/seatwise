import jsQR from 'jsqr'
import { Camera, ImagePlus, RefreshCw, X } from 'lucide-react'
import { useCallback, useEffect, useRef, useState, type ChangeEvent } from 'react'
import RequestError from '../RequestError'

interface BarcodeDetectorResult { rawValue?: string }
interface BarcodeDetectorLike { detect(source: CanvasImageSource): Promise<BarcodeDetectorResult[]> }
type BarcodeDetectorConstructor = new (options?: { formats?: string[] }) => BarcodeDetectorLike

function createBarcodeDetector(): BarcodeDetectorLike | undefined {
  const Constructor = (globalThis as typeof globalThis & { BarcodeDetector?: BarcodeDetectorConstructor }).BarcodeDetector
  if (!Constructor) return undefined
  try { return new Constructor({ formats: ['qr_code'] }) } catch { return undefined }
}

async function loadImageSource(file: File): Promise<{ source: ImageBitmap | HTMLImageElement; width: number; height: number; dispose: () => void } | null> {
  if (typeof createImageBitmap === 'function') {
    try {
      const bitmap = await createImageBitmap(file)
      return { source: bitmap, width: bitmap.width, height: bitmap.height, dispose: () => bitmap.close() }
    } catch { /* Fall through to the FileReader + Image path. */ }
  }
  return new Promise((resolve) => {
    const reader = new FileReader()
    reader.onerror = () => resolve(null)
    reader.onload = () => {
      const image = new Image()
      image.onload = () => resolve({ source: image, width: image.naturalWidth, height: image.naturalHeight, dispose: () => {} })
      image.onerror = () => resolve(null)
      image.src = typeof reader.result === 'string' ? reader.result : ''
    }
    reader.readAsDataURL(file)
  })
}

async function decodeImageFile(file: File): Promise<string | null> {
  if (!file.type.startsWith('image/')) return null
  const loaded = await loadImageSource(file)
  if (!loaded || !loaded.width || !loaded.height) { loaded?.dispose(); return null }
  try {
    const detector = createBarcodeDetector()
    if (detector) {
      try {
        const codes = await detector.detect(loaded.source)
        const raw = codes.find((item) => typeof item.rawValue === 'string')?.rawValue
        if (raw) return raw
      } catch { /* Fall back to jsQR when the native detector cannot read this image. */ }
    }
    const canvas = document.createElement('canvas')
    canvas.width = loaded.width
    canvas.height = loaded.height
    const context = canvas.getContext('2d', { willReadFrequently: true })
    if (!context) return null
    context.drawImage(loaded.source, 0, 0, loaded.width, loaded.height)
    const image = context.getImageData(0, 0, loaded.width, loaded.height)
    return jsQR(image.data, image.width, image.height)?.data ?? null
  } finally {
    loaded.dispose()
  }
}

export default function QrScanner({ pending, error, onDetected, onClose, zoneLabel }: {
  pending: boolean
  error: unknown
  onDetected: (token: string) => Promise<boolean> | boolean | void
  onClose: () => void
  zoneLabel?: string
}) {
  const [camera, setCamera] = useState<'starting' | 'ready' | 'unavailable'>('starting')
  const [restartKey, setRestartKey] = useState(0)
  const [decoding, setDecoding] = useState(false)
  const [fileError, setFileError] = useState('')
  const videoRef = useRef<HTMLVideoElement>(null)
  const streamRef = useRef<MediaStream | null>(null)
  const uploadRef = useRef<HTMLInputElement>(null)
  const captureRef = useRef<HTMLInputElement>(null)
  const closeRef = useRef<HTMLButtonElement>(null)
  const mountedRef = useRef(true)
  const pendingRef = useRef(pending)
  const onDetectedRef = useRef(onDetected)
  const onCloseRef = useRef(onClose)
  const requestRef = useRef(false)
  const lastTokenRef = useRef<string | null>(null)

  useEffect(() => { pendingRef.current = pending }, [pending])
  useEffect(() => { onDetectedRef.current = onDetected }, [onDetected])
  useEffect(() => { onCloseRef.current = onClose }, [onClose])
  useEffect(() => {
    mountedRef.current = true
    return () => { mountedRef.current = false }
  }, [])

  useEffect(() => {
    const previousOverflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    const onKeyDown = (event: KeyboardEvent) => { if (event.key === 'Escape') onCloseRef.current() }
    window.addEventListener('keydown', onKeyDown)
    closeRef.current?.focus()
    return () => {
      document.body.style.overflow = previousOverflow
      window.removeEventListener('keydown', onKeyDown)
    }
  }, [])

  const handleToken = useCallback((value: string) => {
    const token = value.trim()
    if (!token || requestRef.current || pendingRef.current || lastTokenRef.current === token) return
    lastTokenRef.current = token
    requestRef.current = true
    setFileError('')
    void Promise.resolve().then(() => onDetectedRef.current(token)).catch(() => {}).finally(() => {
      requestRef.current = false
    })
  }, [])

  useEffect(() => {
    let cancelled = false
    let timer: number | undefined
    const stopStream = () => {
      streamRef.current?.getTracks().forEach((track) => track.stop())
      streamRef.current = null
      if (videoRef.current) videoRef.current.srcObject = null
    }
    setCamera('starting')
    async function start() {
      if (!navigator.mediaDevices?.getUserMedia) {
        if (!cancelled) setCamera('unavailable')
        return
      }
      try {
        const stream = await navigator.mediaDevices.getUserMedia({ video: { facingMode: { ideal: 'environment' } }, audio: false })
        if (cancelled) { stream.getTracks().forEach((track) => track.stop()); return }
        streamRef.current = stream
        const video = videoRef.current
        if (!video) { stream.getTracks().forEach((track) => track.stop()); return }
        video.srcObject = stream
        setCamera('ready')
        await video.play().catch(() => undefined)
        if (cancelled) return
        const detector = createBarcodeDetector()
        if (detector) {
          const tick = async () => {
            if (cancelled) return
            if (video.readyState >= 2 && video.videoWidth > 0 && !pendingRef.current && !requestRef.current) {
              try {
                const codes = await detector.detect(video)
                const raw = codes.find((item) => typeof item.rawValue === 'string')?.rawValue
                if (raw) handleToken(raw)
              } catch { /* A single undecodable frame does not stop continuous scanning. */ }
            }
            if (!cancelled) timer = window.setTimeout(() => { void tick() }, 200)
          }
          void tick()
        } else {
          const canvas = document.createElement('canvas')
          const context = canvas.getContext('2d', { willReadFrequently: true })
          const tick = () => {
            if (cancelled) return
            if (context && video.readyState >= 2 && video.videoWidth > 0 && !pendingRef.current && !requestRef.current) {
              try {
                canvas.width = video.videoWidth
                canvas.height = video.videoHeight
                context.drawImage(video, 0, 0, canvas.width, canvas.height)
                const image = context.getImageData(0, 0, canvas.width, canvas.height)
                const found = jsQR(image.data, image.width, image.height)
                if (found?.data) handleToken(found.data)
              } catch { /* Ignore frames that are not ready to decode. */ }
            }
            if (!cancelled) timer = window.setTimeout(tick, 250)
          }
          tick()
        }
      } catch {
        if (!cancelled) setCamera('unavailable')
      }
    }
    void start()
    return () => {
      cancelled = true
      if (timer !== undefined) window.clearTimeout(timer)
      stopStream()
    }
  }, [restartKey, handleToken])

  async function onFile(event: ChangeEvent<HTMLInputElement>) {
    const input = event.currentTarget
    const file = input.files?.[0]
    input.value = ''
    if (!file || decoding || pending) return
    setFileError('')
    setDecoding(true)
    try {
      const token = await decodeImageFile(file)
      if (!mountedRef.current) return
      if (token) handleToken(token)
      else setFileError('未识别到二维码，请上传清晰的二维码图片或重新拍摄。')
    } catch {
      if (mountedRef.current) setFileError('二维码图片识别失败，请重新上传或拍摄。')
    } finally {
      if (mountedRef.current) setDecoding(false)
    }
  }

  function restart() {
    lastTokenRef.current = null
    requestRef.current = false
    setFileError('')
    setRestartKey((value) => value + 1)
  }

  return <div className="fixed inset-0 z-50 overflow-y-auto bg-slate-950/95 text-white" role="dialog" aria-modal="true" aria-label="扫码签到">
    <div className="mx-auto flex min-h-svh w-full min-w-0 max-w-md flex-col gap-4 px-4 py-4 sm:justify-center">
      <header className="flex items-center justify-between gap-3">
        <div className="min-w-0">
          <h2 className="text-lg font-semibold">扫码签到</h2>
          {zoneLabel && <p className="truncate text-sm text-slate-300">{zoneLabel}</p>}
        </div>
        <button ref={closeRef} type="button" className="inline-flex min-h-11 min-w-11 shrink-0 items-center justify-center rounded-lg border border-white/25 text-white" aria-label="关闭扫码" onClick={onClose}><X aria-hidden="true" size={22} /></button>
      </header>
      <div className="relative aspect-square w-full overflow-hidden rounded-2xl border border-white/15 bg-black">
        <video ref={videoRef} className="size-full object-cover" autoPlay muted playsInline aria-label="摄像头扫码预览" />
        {camera === 'starting' && <div className="absolute inset-0 flex items-center justify-center bg-slate-950/70 p-4 text-center text-sm">正在打开摄像头…</div>}
        {camera === 'unavailable' && <div className="absolute inset-0 flex items-center justify-center bg-slate-950/85 p-5 text-center text-sm leading-6">无法打开摄像头。<br />请使用下方的图片上传或拍摄识别。</div>}
        {camera === 'ready' && <div aria-hidden="true" className="pointer-events-none absolute inset-8 rounded-xl border-2 border-white/80 shadow-[0_0_0_9999px_rgba(0,0,0,0.35)]" />}
      </div>
      {pending && <p role="status" className="text-center text-sm">正在签到…</p>}
      {error !== undefined && <div className="rounded-xl bg-white p-1 text-slate-900"><RequestError error={error} /></div>}
      {fileError && <p role="alert" className="rounded-lg border border-rose-300 bg-rose-50 p-3 text-sm text-rose-900">{fileError}</p>}
      <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
        <button type="button" className="sw-button min-h-12 bg-white text-slate-900" disabled={decoding || pending} onClick={() => uploadRef.current?.click()}><ImagePlus aria-hidden="true" size={18} />上传二维码图片</button>
        <button type="button" className="sw-button min-h-12 bg-white text-slate-900" disabled={decoding || pending} onClick={() => captureRef.current?.click()}><Camera aria-hidden="true" size={18} />拍摄二维码</button>
      </div>
      <input ref={uploadRef} type="file" accept="image/*" className="sr-only" aria-label="选择二维码图片" onChange={onFile} />
      <input ref={captureRef} type="file" accept="image/*" capture="environment" className="sr-only" aria-label="拍摄二维码照片" onChange={onFile} />
      <div className="flex justify-center">
        <button type="button" className="sw-button min-h-11 bg-white text-slate-900" disabled={pending || decoding} onClick={restart}><RefreshCw aria-hidden="true" size={18} />重新扫描</button>
      </div>
    </div>
  </div>
}
