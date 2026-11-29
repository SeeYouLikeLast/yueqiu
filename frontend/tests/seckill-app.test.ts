import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'
import { afterEach, expect, it, vi } from 'vitest'
import App from '../src/App.vue'

afterEach(() => { vi.clearAllTimers(); vi.useRealTimers(); vi.unstubAllGlobals(); vi.unstubAllEnvs() })

it('keeps v2 off by default without initiating a v2 request', async () => {
  vi.stubEnv('VITE_SECKILL_V2_ENABLED', '')
  vi.stubGlobal('localStorage', { getItem: () => '' })
  const network = vi.fn(() => { throw new Error('No network expected during SSR') })
  vi.stubGlobal('fetch', network)
  const html = await renderToString(createSSRApp(App))
  expect(html).not.toContain('场所秒杀 v2')
  expect(html).toContain('附近')
  expect(network).not.toHaveBeenCalled()
})

it('does not render the deferred venue v2 activity entry for a guest', async () => {
  vi.useFakeTimers()
  vi.stubEnv('VITE_SECKILL_V2_ENABLED', 'true')
  vi.stubGlobal('localStorage', { getItem: () => '' })
  const network = vi.fn(() => { throw new Error('Guest must not call authenticated v2 endpoints') })
  vi.stubGlobal('fetch', network)
  const html = await renderToString(createSSRApp(App))
  expect(html).not.toContain('场所秒杀 v2')
  expect(html).not.toContain('暂无可展示的 v2 活动')
  expect(network).not.toHaveBeenCalled()
})

it('does not query deferred venue v2 activities on the signed-in home page', async () => {
  vi.useFakeTimers()
  vi.stubEnv('VITE_SECKILL_V2_ENABLED', 'true')
  vi.stubGlobal('localStorage', { getItem: () => 'token' })
  vi.stubGlobal('sessionStorage', { getItem: () => null })
  const network = vi.fn(async () => new Response(JSON.stringify({ code: 503, message: '暂不可用', data: null }), { status: 503 }))
  vi.stubGlobal('fetch', network)
  await renderToString(createSSRApp(App))
  expect(network).not.toHaveBeenCalled()
})

it('loads public equipment activities for guests and asks for login only on purchase', async () => {
  vi.useFakeTimers()
  vi.stubEnv('VITE_SECKILL_V2_ENABLED', 'true')
  vi.stubGlobal('localStorage', { getItem: () => '' })
  vi.stubGlobal('window', { setTimeout, clearTimeout })
  const network = vi.fn(async () => new Response(JSON.stringify({ code: 0, data: [] })))
  vi.stubGlobal('fetch', network)
  let state: any
  const app = createSSRApp(App)
  app.mixin({ created() {
    if (this.$.setupState.loadV2Activities) {
      state = this.$.setupState
      state.activeTab = 'equipment'
      void state.loadV2Activities()
    }
  } })
  const html = await renderToString(app)
  expect(network.mock.calls.length).toBeGreaterThan(0)
  expect(String(network.mock.calls[0]?.[0])).toContain('/seckill/v2/activities/2')
  expect(html).not.toContain('登录后查看秒杀活动')
  await state.submitV2Seckill({ type: 2, activityId: '7' })
  expect(state.authPageVisible).toBe(true)
  expect(state.authReturnTab).toBe('equipment')
  expect(network.mock.calls.every(call => !String(call[0]).includes('/requests'))).toBe(true)
})

it.each(['', 'token'])('keeps guest purchase entry clickable while enforcing availability after login (%s)', async (token) => {
  vi.useFakeTimers()
  vi.stubEnv('VITE_SECKILL_V2_ENABLED', 'true')
  vi.stubGlobal('localStorage', { getItem: () => token })
  vi.stubGlobal('sessionStorage', { getItem: () => null })
  const app = createSSRApp(App)
  app.mixin({ created() {
    const state = this.$.setupState
    if (state.loadV2Activities) {
      state.activeTab = 'equipment'
      state.v2Activities = [{ activityId: '7', type: 2, productName: 'Expired fixture', coverUrl: '/objects/old-minio.png', seckillPrice: '64.00', purchasable: false }]
    }
  } })
  const html = await renderToString(app)
  const section = html.split('seckill-v2-activities')[1]?.split('</section>')[0] || ''
  expect(section).toContain('data:image/svg+xml')
  expect(section).not.toContain('/objects/old-minio.png')
  if (token) {
    expect(section).toMatch(/<button[^>]*disabled[^>]*>暂不可购<\/button>/)
  } else {
    expect(section).toMatch(/<button(?=[^>]*class="primary")(?![^>]*disabled)[^>]*>抢购<\/button>/)
    expect(section).not.toContain('暂不可购')
  }
})

it('offers an enabled result entry on the pending product without a global progress card', async () => {
  vi.useFakeTimers()
  vi.stubEnv('VITE_SECKILL_V2_ENABLED', 'true')
  vi.stubGlobal('localStorage', { getItem: () => 'token' })
  vi.stubGlobal('sessionStorage', { getItem: () => null })
  vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({ code: 0, data: [] }))))
  const app = createSSRApp(App)
  app.mixin({ created() {
    const state = this.$.setupState
    if (state.loadV2Activities) {
      state.activeTab = 'equipment'
      state.v2Activities = [{ activityId: '7', type: 2, productName: '球拍', seckillPrice: '64.00', purchasable: false }]
      state.v2.hasAttempt = true
      state.v2.activeActivityId = '7'
      state.v2.busy = true
    }
  } })
  const html = await renderToString(app)
  expect(html).not.toContain('seckill-v2-state')
  expect(html).toMatch(/<button(?![^>]*disabled)[^>]*>查看抢购结果<\/button>/)
})

async function signedInCheckoutApp() {
  vi.useFakeTimers()
  vi.stubEnv('VITE_SECKILL_V2_ENABLED', 'true')
  const values = new Map([['hm_badminton_token', 'stale-token']])
  vi.stubGlobal('localStorage', { getItem: (key: string) => values.get(key) || null, setItem: (key: string, value: string) => values.set(key, value), removeItem: (key: string) => values.delete(key) })
  vi.stubGlobal('sessionStorage', { getItem: () => null, setItem: vi.fn(), removeItem: vi.fn() })
  vi.stubGlobal('window', { setTimeout, clearTimeout })
  let state: any
  const app = createSSRApp(App)
  app.mixin({ created() { if (this.$.setupState.submitV2Seckill) { state = this.$.setupState; state.activeTab = 'equipment' } } })
  await renderToString(app)
  return state
}

it('checks a stale login before opening the cashier and redirects on 401 without submitting', async () => {
  const state = await signedInCheckoutApp()
  let finish!: (r: Response) => void
  const network = vi.fn(() => new Promise<Response>(resolve => { finish = resolve }))
  vi.stubGlobal('fetch', network)
  const buying = state.submitV2Seckill({ type: 2, activityId: '7', productName: '球拍', seckillPrice: '64.00' })
  expect(state.v2.modalVisible).toBe(false)
  expect(String(network.mock.calls[0]?.[0])).toBe('/api/auth/me')
  finish(new Response(JSON.stringify({ code: 401, message: '请先登录', data: null }), { status: 401 }))
  await buying
  expect(state.authPageVisible).toBe(true)
  expect(state.authReturnTab).toBe('equipment')
  expect(state.authToken).toBe('')
  expect(state.v2.modalVisible).toBe(false)
  expect(network).toHaveBeenCalledTimes(1)
})

it('opens login immediately when a later checkout request returns 401', async () => {
  const state = await signedInCheckoutApp()
  vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({ code: 401, message: '请先登录', data: null }), { status: 401 })))
  await state.v2.openOrder('7')
  expect(state.authPageVisible).toBe(true)
  expect(state.v2.modalVisible).toBe(false)
})

it('submits once only after login verification succeeds, even on repeated clicks', async () => {
  const state = await signedInCheckoutApp()
  let finish!: (r: Response) => void
  const network = vi.fn(async (url: string, init: RequestInit) => {
    if (url === '/api/seckill/v2/events') return new Response('', { status: 503 })
    if (url === '/api/auth/me') return new Promise<Response>(resolve => { finish = resolve })
    return new Response(JSON.stringify({ code: 0, data: { requestId: JSON.parse(init.body as string).requestId,
      type: 2, activityId: '7', state: 'QUEUING', orderId: null, reasonCode: null, admissionExpireAt: Date.now() + 30000,
      pollAfterMs: 1000, serverTime: Date.now(), releasePending: false } }))
  })
  vi.stubGlobal('fetch', network)
  const activity = { type: 2, activityId: '7', productName: '球拍', seckillPrice: '64.00' }
  const first = state.submitV2Seckill(activity)
  await state.submitV2Seckill(activity)
  expect(network).toHaveBeenCalledTimes(1)
  expect(state.v2.modalVisible).toBe(false)
  finish(new Response(JSON.stringify({ code: 0, data: { id: 1 } })))
  await first
  expect(state.v2.modalVisible).toBe(true)
  const business = network.mock.calls.filter(call => call[0] !== '/api/seckill/v2/events')
  expect(business).toHaveLength(2)
  expect(business[1][0]).toContain('/requests')
})

it('times out login verification without opening a cashier or treating a network failure as logout', async () => {
  const state = await signedInCheckoutApp()
  vi.stubGlobal('fetch', vi.fn((_: string, init: RequestInit) => new Promise((_, reject) => {
    init.signal?.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')))
  })))
  const buying = state.submitV2Seckill({ type: 2, activityId: '7' })
  await vi.advanceTimersByTimeAsync(5000)
  await buying
  expect(state.v2.modalVisible).toBe(false)
  expect(state.authPageVisible).toBe(false)
  expect(state.authToken).toBe('stale-token')
  expect(state.v2AuthChecking).toBe('')
  expect(state.message).toContain('验证超时')
})

it('does not clear a newer token when the old login check returns 401', async () => {
  const state = await signedInCheckoutApp()
  let finish!: (r: Response) => void
  vi.stubGlobal('fetch', vi.fn(() => new Promise<Response>(resolve => { finish = resolve })))
  const buying = state.submitV2Seckill({ type: 2, activityId: '7' })
  localStorage.setItem('hm_badminton_token', 'new-token')
  finish(new Response(JSON.stringify({ code: 401, message: '请先登录', data: null }), { status: 401 }))
  await buying
  expect(localStorage.getItem('hm_badminton_token')).toBe('new-token')
  expect(state.authPageVisible).toBe(false)
  expect(state.v2.modalVisible).toBe(false)
})
