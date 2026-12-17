import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, expect, test, vi } from 'vitest'
import QrScanner from './QrScanner'

const jsQrMock = vi.hoisted(() => vi.fn())
vi.mock('jsqr', () => ({ default: jsQrMock }))

function mockCamera() {
  const stop = vi.fn()
  const stream = { getTracks: () => [{ stop }] } as unknown as MediaStream
  const getUserMedia = vi.fn(async () => stream)
  Object.defineProperty(navigator, 'mediaDevices', { configurable: true, value: { getUserMedia } })
  return { getUserMedia, stop }
}

function stubCanvas() {
  const context = {
    drawImage: vi.fn(),
    getImageData: vi.fn(() => ({ data: new Uint8ClampedArray(4), width: 1, height: 1 })),
  }
  Object.defineProperty(HTMLCanvasElement.prototype, 'getContext', { configurable: true, value: vi.fn(() => context) })
  return context
}

beforeEach(() => {
  jsQrMock.mockReset()
  Object.defineProperty(HTMLMediaElement.prototype, 'play', { configurable: true, value: vi.fn(async () => undefined) })
  Object.defineProperty(HTMLMediaElement.prototype, 'readyState', { configurable: true, get: () => 4 })
  Object.defineProperty(HTMLVideoElement.prototype, 'videoWidth', { configurable: true, get: () => 320 })
  Object.defineProperty(HTMLVideoElement.prototype, 'videoHeight', { configurable: true, get: () => 240 })
  Object.defineProperty(HTMLMediaElement.prototype, 'srcObject', { configurable: true, writable: true, value: null })
})

afterEach(() => {
  cleanup()
  vi.useRealTimers()
  vi.unstubAllGlobals()
  Object.defineProperty(navigator, 'mediaDevices', { configurable: true, value: undefined })
  Object.defineProperty(globalThis, 'BarcodeDetector', { configurable: true, writable: true, value: undefined })
})

test('有原生 BarcodeDetector 时持续识别并去除重复提交，关闭时停止摄像头轨道', async () => {
  vi.useFakeTimers()
  const { stop } = mockCamera()
  const detect = vi.fn(async () => [{ rawValue: ' SWQR1.native.token ' }])
  vi.stubGlobal('BarcodeDetector', class { detect = detect })
  let finish!: (value: boolean) => void
  const onDetected = vi.fn(() => new Promise<boolean>((resolve) => { finish = resolve }))
  vi.stubGlobal('fetch', vi.fn(() => { throw new Error('扫描组件不应自行发起网络请求') }))
  const onClose = vi.fn()
  const view = render(<MemoryRouter>
    <QrScanner pending={false} error={undefined} onDetected={onDetected} onClose={onClose} zoneLabel="东区 · E-01" />
  </MemoryRouter>)
  const dialog = screen.getByRole('dialog', { name: '扫码签到' })
  expect(dialog.className).toContain('fixed inset-0')
  expect(screen.getByRole('button', { name: '关闭扫码' }).className).toContain('min-h-11')
  expect(screen.getByRole('button', { name: '上传二维码图片' }).className).toContain('min-h-12')
  expect(screen.getByRole('button', { name: '拍摄二维码' }).className).toContain('min-h-12')
  expect(screen.getByLabelText('拍摄二维码照片').getAttribute('capture')).toBe('environment')
  await act(async () => { await vi.advanceTimersByTimeAsync(250) })
  expect(onDetected).toHaveBeenCalledTimes(1)
  expect(onDetected).toHaveBeenCalledWith('SWQR1.native.token')
  expect(detect.mock.calls.length).toBeGreaterThanOrEqual(1)
  expect(dialog.textContent).not.toContain('SWQR1.native.token')
  await act(async () => { await vi.advanceTimersByTimeAsync(1_000) })
  expect(onDetected).toHaveBeenCalledTimes(1)
  await act(async () => { finish(true); await vi.advanceTimersByTimeAsync(600) })
  expect(onDetected).toHaveBeenCalledTimes(1)
  expect(detect.mock.calls.length).toBeGreaterThan(1)
  expect(stop).not.toHaveBeenCalled()
  view.unmount()
  expect(stop).toHaveBeenCalledTimes(1)
})

test('缺少原生 BarcodeDetector 时回退到 jsQR 识别摄像头画面', async () => {
  vi.useFakeTimers()
  mockCamera()
  stubCanvas()
  jsQrMock.mockReturnValue({ data: 'SWQR1.jsqr.token' })
  Object.defineProperty(globalThis, 'BarcodeDetector', { configurable: true, writable: true, value: undefined })
  const onDetected = vi.fn(() => true)
  render(<MemoryRouter><QrScanner pending={false} error={undefined} onDetected={onDetected} onClose={() => {}} /></MemoryRouter>)
  await act(async () => { await vi.advanceTimersByTimeAsync(300) })
  expect(onDetected).toHaveBeenCalledTimes(1)
  expect(onDetected).toHaveBeenCalledWith('SWQR1.jsqr.token')
  expect(jsQrMock).toHaveBeenCalled()
})

test('摄像头不可用时展示图片上传与拍摄入口，并通过上传图片识别二维码且不保留文件', async () => {
  Object.defineProperty(navigator, 'mediaDevices', { configurable: true, value: undefined })
  stubCanvas()
  jsQrMock.mockReturnValue({ data: 'SWQR1.upload.token' })
  const close = vi.fn()
  const bitmap = { width: 32, height: 32, close }
  vi.stubGlobal('createImageBitmap', vi.fn(async () => bitmap))
  const onDetected = vi.fn(() => true)
  render(<MemoryRouter><QrScanner pending={false} error={undefined} onDetected={onDetected} onClose={() => {}} /></MemoryRouter>)
  expect(await screen.findByText(/无法打开摄像头/)).toBeTruthy()
  expect(screen.getByText(/请使用下方的图片上传或拍摄识别/)).toBeTruthy()
  const input = screen.getByLabelText<HTMLInputElement>('选择二维码图片')
  const file = new File(['not-saved'], 'qr.png', { type: 'image/png' })
  fireEvent.change(input, { target: { files: [file] } })
  await waitFor(() => expect(onDetected).toHaveBeenCalledWith('SWQR1.upload.token'))
  expect(close).toHaveBeenCalledTimes(1)
  expect(input.value).toBe('')
  expect(screen.queryByText(/未识别到二维码/)).toBeNull()
})

test('上传非图片或无法识别的图片时给出明确中文提示，重新扫描可清除提示', async () => {
  Object.defineProperty(navigator, 'mediaDevices', { configurable: true, value: undefined })
  stubCanvas()
  jsQrMock.mockReturnValue(null)
  vi.stubGlobal('createImageBitmap', vi.fn(async () => ({ width: 32, height: 32, close: vi.fn() })))
  const onDetected = vi.fn()
  render(<MemoryRouter><QrScanner pending={false} error={undefined} onDetected={onDetected} onClose={() => {}} /></MemoryRouter>)
  const input = screen.getByLabelText<HTMLInputElement>('选择二维码图片')
  fireEvent.change(input, { target: { files: [new File(['x'], 'qr.png', { type: 'image/png' })] } })
  expect(await screen.findByRole('alert')).toBeTruthy()
  expect(screen.getByText('未识别到二维码，请上传清晰的二维码图片或重新拍摄。')).toBeTruthy()
  expect(onDetected).not.toHaveBeenCalled()
  fireEvent.click(screen.getByRole('button', { name: '重新扫描' }))
  expect(screen.queryByRole('alert')).toBeNull()
})
