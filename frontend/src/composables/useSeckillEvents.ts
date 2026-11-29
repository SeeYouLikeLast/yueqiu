import { ApiError, getToken, streamApi } from '../api/client'

/** A disposable connection with bounded backoff. READY always triggers a database query. */
export function connectSeckillEvents(token: string, onEvent: (event: string, data: unknown) => void, onExpired: () => void) {
  let stopped = false
  let controller: AbortController | null = null
  let retry: ReturnType<typeof setTimeout> | undefined
  let watchdog: ReturnType<typeof setTimeout> | undefined
  let backoff = 1000
  function touch() {
    clearTimeout(watchdog)
    watchdog = setTimeout(() => controller?.abort(), 45000)
  }
  async function connect() {
    if (stopped || getToken() !== token) return
    const own = controller = new AbortController()
    touch()
    try {
      await streamApi('/seckill/v2/events', { method: 'GET', signal: own.signal }, (event, data) => {
        if (stopped || own.signal.aborted || getToken() !== token) return
        touch()
        if (event === 'ready') backoff = 1000
        onEvent(event, data)
      })
    } catch (e) {
      // 另一标签页可能已更新登录；旧连接迟到的 401 不能清除新会话。
      if (!stopped && !own.signal.aborted && getToken() === token && e instanceof ApiError && e.status === 401) {
        stopped = true; onExpired()
      }
    } finally {
      clearTimeout(watchdog)
      if (!stopped && getToken() === token) {
        retry = setTimeout(() => { void connect() }, backoff + Math.floor(Math.random() * 1000))
        backoff = Math.min(backoff * 2, 30000)
      }
    }
  }
  void connect()
  return () => { stopped = true; clearTimeout(retry); clearTimeout(watchdog); controller?.abort() }
}
