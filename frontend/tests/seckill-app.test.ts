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

it('renders the explicit v2 activity entry without starting checkout for a guest', async () => {
  vi.useFakeTimers()
  vi.stubEnv('VITE_SECKILL_V2_ENABLED', 'true')
  vi.stubGlobal('localStorage', { getItem: () => '' })
  const network = vi.fn(() => { throw new Error('Guest must not call authenticated v2 endpoints') })
  vi.stubGlobal('fetch', network)
  const html = await renderToString(createSSRApp(App))
  expect(html).toContain('场所秒杀 v2')
  expect(html).toContain('登录后查看秒杀活动')
  expect(network).not.toHaveBeenCalled()
})

it('a failed v2 read stays in the v2 flow without calling legacy purchase endpoints', async () => {
  vi.useFakeTimers()
  vi.stubEnv('VITE_SECKILL_V2_ENABLED', 'true')
  vi.stubGlobal('localStorage', { getItem: () => 'token' })
  vi.stubGlobal('sessionStorage', { getItem: () => null })
  const network = vi.fn(async () => new Response(JSON.stringify({ code: 503, message: '暂不可用', data: null }), { status: 503 }))
  vi.stubGlobal('fetch', network)
  await renderToString(createSSRApp(App))
  expect(network).toHaveBeenCalledTimes(1)
  expect(network.mock.calls[0][0]).toBe('/api/seckill/v2/activities/1?')
})
