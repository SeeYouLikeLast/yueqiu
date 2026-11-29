import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { connectSeckillEvents } from '../src/composables/useSeckillEvents'
let close: (() => void) | undefined
beforeEach(() => { vi.useFakeTimers(); vi.stubGlobal('localStorage', { getItem: () => 'token' }); vi.spyOn(Math, 'random').mockReturnValue(0) })
afterEach(() => { close?.(); close = undefined; vi.useRealTimers(); vi.unstubAllGlobals(); vi.restoreAllMocks() })
it('reconnects after EOF and delivers READY again for snapshot recovery', async () => {
  const events = vi.fn()
  const network = vi.fn(async () => new Response('event: ready\ndata: {}\n\n', { headers: { 'Content-Type': 'text/event-stream' } }))
  vi.stubGlobal('fetch', network)
  close = connectSeckillEvents('token', events, vi.fn())
  await vi.advanceTimersByTimeAsync(0)
  expect(events).toHaveBeenCalledTimes(1)
  await vi.advanceTimersByTimeAsync(1000)
  expect(events).toHaveBeenCalledTimes(2)
  close()
  await vi.advanceTimersByTimeAsync(60000)
  expect(network).toHaveBeenCalledTimes(2)
})
it('401 ends reconnects and reports expired authentication', async () => {
  const expired = vi.fn()
  const network = vi.fn(async () => new Response('{"message":"login"}', { status: 401 }))
  vi.stubGlobal('fetch', network)
  close = connectSeckillEvents('token', vi.fn(), expired)
  await vi.advanceTimersByTimeAsync(70000)
  expect(expired).toHaveBeenCalledOnce()
  expect(network).toHaveBeenCalledOnce()
})
it('ignores a late 401 after another tab has replaced the login token', async () => {
  let token = 'token'
  let finish!: (response: Response) => void
  vi.stubGlobal('localStorage', { getItem: () => token })
  const expired = vi.fn()
  const network = vi.fn(() => new Promise<Response>(resolve => { finish = resolve }))
  vi.stubGlobal('fetch', network)
  close = connectSeckillEvents('token', vi.fn(), expired)
  token = 'new-login'
  finish(new Response('{"message":"login"}', { status: 401 }))
  await vi.advanceTimersByTimeAsync(70000)
  expect(expired).not.toHaveBeenCalled()
  expect(network).toHaveBeenCalledOnce()
})
it('aborts a silent connection after 45 seconds and reconnects', async () => {
  const network = vi.fn((_url: string, init: RequestInit) => new Promise<Response>((_resolve, reject) => {
    init.signal!.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')))
  }))
  vi.stubGlobal('fetch', network)
  close = connectSeckillEvents('token', vi.fn(), vi.fn())
  await vi.advanceTimersByTimeAsync(45000)
  expect(network.mock.calls[0][1].signal!.aborted).toBe(true)
  await vi.advanceTimersByTimeAsync(1000)
  expect(network).toHaveBeenCalledTimes(2)
})
