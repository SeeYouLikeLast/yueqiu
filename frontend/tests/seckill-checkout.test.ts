import { effectScope, ref } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useSeckillCheckout } from '../src/composables/useSeckillCheckout'
import { seckillApi } from '../src/api/seckill'

const hugeId = '9223372036854775806'
const request = (patch = {}) => ({ requestId: '00000000-0000-4000-8000-000000000001', type: 2, activityId: hugeId,
  state: 'QUEUING', orderId: null, reasonCode: null, admissionExpireAt: 40000, pollAfterMs: 1000, serverTime: 10000, releasePending: false, ...patch })
const order = (patch = {}) => ({ orderId: hugeId, orderNo: `SK${hugeId}`, requestId: request().requestId, type: 2,
  activityId: hugeId, productId: hugeId, inventoryId: null, productName: '球拍', quantity: 1, amount: '99.00', currency: 'CNY',
  status: 'WAIT_PAY', payExpireAt: 25000, paidAt: null, closedAt: null, closeReason: null, canPay: true,
  paymentId: null, paymentStatus: null, refundStatus: null, emailStatus: 'NOT_CREATED', releasePending: false, createdAt: 10000, serverTime: 10000, ...patch })
const payment = (patch = {}) => ({ paymentId: hugeId, orderId: hugeId, merchantPaymentNo: `SKPAY${hugeId}`, amount: '99.00',
  currency: 'CNY', status: 'WAITING', providerStatus: null, expireAt: 25000, paidAt: null, canConfirm: true, cashierMode: 'MOCK', serverTime: 10000, ...patch })
const scopes: ReturnType<typeof effectScope>[] = []
function setup(enabled = true, extra = {}) {
  localStorage.setItem('hm_badminton_token', 'user-a')
  const session = ref('user-a')
  const scope = effectScope(); scopes.push(scope)
  const checkout = scope.run(() => useSeckillCheckout(session, { enabled, eventsEnabled: false, fallbackMs: 1000, jitterMs: 0, ...extra }))!
  return { checkout, session, scope }
}
let routes: (url: string, init: RequestInit) => unknown
let history: { url: string; init: RequestInit }[]
function storage() {
  const values = new Map<string, string>()
  return { getItem: (k: string) => values.get(k) ?? null, setItem: (k: string, v: string) => values.set(k, v), removeItem: (k: string) => values.delete(k) }
}
beforeEach(() => {
  vi.useFakeTimers(); vi.setSystemTime(1000); history = []
  vi.stubGlobal('localStorage', storage()); vi.stubGlobal('sessionStorage', storage())
  vi.stubGlobal('document', { hidden: false })
  let uuid = 0
  vi.stubGlobal('crypto', { randomUUID: () => `00000000-0000-4000-8000-${String(++uuid).padStart(12, '0')}` })
  routes = () => { throw new Error('unexpected request') }
  vi.stubGlobal('fetch', vi.fn(async (url: string, init: RequestInit = {}) => {
    history.push({ url, init })
    const data = await routes(url, init)
    if (data instanceof Response) return data
    return new Response(JSON.stringify({ code: 0, message: 'ok', data }), { status: 202 })
  }))
})
afterEach(() => { scopes.splice(0).forEach(s => s.stop()); vi.useRealTimers(); vi.unstubAllGlobals() })

describe('v2 checkout state and network contracts', () => {
  it('keeps payment available during a background poll and gives the click priority over its stale result', async () => {
    let resolvePoll!: (value: unknown) => void
    let reads = 0
    routes = url => url.includes('/mock-payments/') ? { providerStatus: 'SUCCESS', message: '等待确认' }
      : url.endsWith('/payments') ? payment()
      : ++reads === 2 ? new Promise(r => { resolvePoll = r }) : order()
    const { checkout } = setup()
    await checkout.openOrder(hugeId)
    await vi.advanceTimersByTimeAsync(1000)
    expect(checkout.busy.value).toBe(false)
    const pollSignal = history[1].init.signal!
    await checkout.confirm()
    expect(pollSignal.aborted).toBe(true)
    expect(history.filter(h => h.url.includes('/mock-payments/'))).toHaveLength(1)
    resolvePoll(order({ status: 'CLOSED' }))
    await vi.advanceTimersByTimeAsync(0)
    expect(checkout.order.value?.status).toBe('WAIT_PAY')
    expect(checkout.busy.value).toBe(false)
  })
  it('ignores a double click while preparing payment and discards preparation after session switch', async () => {
    let resolve!: (value: unknown) => void
    routes = url => url.endsWith('/payments') ? new Promise(r => { resolve = r }) : order()
    const { checkout, session } = setup()
    await checkout.openOrder(hugeId)
    const paying = checkout.confirm()
    await checkout.confirm()
    expect(history.filter(h => h.url.endsWith('/payments'))).toHaveLength(1)
    session.value = 'user-b'
    resolve(payment())
    await paying
    expect(checkout.order.value).toBeNull()
    expect(history.some(h => h.url.includes('/mock-payments/'))).toBe(false)
  })
  it('confirms in one action from no payment and retains the same attempt after an uncertain response', async () => {
    let confirms = 0
    routes = url => url.includes('/mock-payments/') ? (++confirms === 1 ? Promise.reject(new Error('offline'))
      : { providerStatus: 'SUCCESS', message: '等待订单确认' })
      : url.endsWith('/payments') ? payment() : order()
    const { checkout } = setup()
    await checkout.openOrder(hugeId)
    await checkout.confirm()
    expect(checkout.error.value).toBe('offline')
    await checkout.confirm()
    const sent = history.filter(h => h.url.includes('/mock-payments/'))
    expect(sent).toHaveLength(2)
    expect(JSON.parse(sent[0].init.body as string).attemptId).toBe(JSON.parse(sent[1].init.body as string).attemptId)
    expect(checkout.order.value?.status).toBe('WAIT_PAY')
    expect(checkout.canConfirm.value).toBe(false)
  })

  it.each([{ status: 'CREATING', canConfirm: false }, { canConfirm: false },
    { providerStatus: 'SUCCESS' }, { cashierMode: 'REAL' }, { serverTime: 26000 }])
  ('does not confirm an automatically prepared payment without current permission: %j', async patch => {
    routes = url => url.endsWith('/payments') ? payment(patch) : order()
    const { checkout } = setup()
    await checkout.openOrder(hugeId)
    await checkout.confirm()
    expect(checkout.payment.value?.paymentId).toBe(hugeId)
    expect(history.some(h => h.url.includes('/mock-payments/'))).toBe(false)
    expect(checkout.order.value?.status).toBe('WAIT_PAY')
  })

  it('accepts terminal cancellation without retaining cashier payment or pending notice', async () => {
    routes = url => url.endsWith('/cancel') ? order({ status: 'CLOSED', canPay: false, releasePending: true })
      : url.includes('/payments') ? payment() : order({ paymentId: hugeId })
    const { checkout } = setup();await checkout.openOrder(hugeId)
    checkout.notice.value = '订单确认可能稍后完成';await checkout.cancel()
    expect(checkout.payment.value).toBeNull();expect(checkout.notice.value).toBe('')
    expect(checkout.order.value?.releasePending).toBe(true)
    expect(checkout.hasAttempt.value).toBe(true)
  })
  it.each(['PAID', 'CLOSED'])('clears pending payment presentation on %s, refresh and reopen while release polling stays active', async status => {
    let terminal = false, releasePending = status === 'CLOSED'
    routes = url => url.includes('/payments') ? payment() : order({ paymentId: hugeId,
      ...(terminal ? { status, canPay: false, releasePending } : {}) })
    const { checkout } = setup()
    await checkout.openOrder(hugeId)
    checkout.notice.value = '订单确认可能稍后完成'
    expect(checkout.payment.value?.status).toBe('WAITING')
    terminal = true
    await checkout.refresh()
    expect(checkout.payment.value).toBeNull()
    expect(checkout.notice.value).toBe('')
    expect(checkout.order.value?.releasePending).toBe(releasePending)
    checkout.closeModal(); await checkout.openOrder(hugeId)
    expect(checkout.payment.value).toBeNull()
    releasePending = false
    await checkout.refresh()
    expect(checkout.order.value?.releasePending).toBe(false)
    const count = history.length
    await vi.advanceTimersByTimeAsync(10000)
    expect(history).toHaveLength(count)
  })
  it.each(['ACTIVITY_WINDOW_CLOSED', 'SOLD_OUT', 'REQUEST_ID_CONFLICT'])('submit 409 %s unlocks the tab and persisted recovery without releasing server resources', async reason => {
    const otherActivity = '9223372036854775805'
    routes = (url, init) => init.method === 'POST'
      ? new Response(JSON.stringify({ code: 409, message: reason, data: null }), { status: 409 })
      : order({ status: 'PAID', canPay: false })
    const first = setup()
    await first.checkout.start(2, hugeId)
    expect(first.checkout.error.value).toBe(reason)
    expect(first.checkout.hasAttempt.value).toBe(false)
    await vi.advanceTimersByTimeAsync(10000)
    expect(history).toHaveLength(1)
    first.scope.stop()
    const restored = setup()
    expect(restored.checkout.hasAttempt.value).toBe(false)
    await restored.checkout.openOrder(hugeId)
    expect(restored.checkout.order.value?.status).toBe('PAID')
    expect(restored.checkout.modalVisible.value).toBe(true)
    restored.checkout.closeModal()
    routes = (_, init) => request({ activityId: otherActivity, requestId: JSON.parse(init.body as string).requestId })
    await restored.checkout.start(2, otherActivity)
    expect(restored.checkout.request.value?.activityId).toBe(otherActivity)
    expect(history[2].url).toBe(`/api/seckill/v2/2/${otherActivity}/requests`)
    expect(JSON.parse(history[2].init.body as string).requestId).toBe('00000000-0000-4000-8000-000000000002')
    expect(history.some(h => h.url.endsWith('/cancel'))).toBe(false)
  })

  it.each([404, 503])('preserves original UUID for ambiguous submit HTTP %s and lookup 404 across refresh', async status => {
    routes = (_, init) => new Response(JSON.stringify({ code: init.method === 'POST' ? status : 404, message: '结果待核实', data: null }),
      { status: init.method === 'POST' ? status : 404 })
    const first = setup()
    await first.checkout.start(2, hugeId)
    await vi.advanceTimersByTimeAsync(1000)
    await first.checkout.retry()
    expect(first.checkout.hasAttempt.value).toBe(true)
    first.scope.stop()
    const restored = setup()
    expect(restored.checkout.hasAttempt.value).toBe(true)
    await restored.checkout.retry()
    const posts = history.filter(h => h.init.method === 'POST')
    expect(posts.map(h => JSON.parse(h.init.body as string).requestId)).toEqual([
      '00000000-0000-4000-8000-000000000001', '00000000-0000-4000-8000-000000000001', '00000000-0000-4000-8000-000000000001'
    ])
  })

  it('adopts the existing owner request for the next poll and refresh recovery until an order exists', async () => {
    const canonical = '00000000-0000-4000-8000-000000000099'
    let created = false
    routes = (url, init) => {
      if (init.method === 'POST') return request({ requestId: canonical })
      if (url.endsWith(`/requests/${canonical}`)) return request({ requestId: canonical,
        state: created ? 'ORDER_CREATED' : 'CONFIRMING', orderId: created ? hugeId : null })
      if (url.includes('/requests/')) return new Response(JSON.stringify({ code: 404, message: '请求不存在', data: null }), { status: 404 })
      return order({ requestId: canonical })
    }
    const first = setup()
    await first.checkout.start(2, hugeId)
    expect(first.checkout.request.value?.requestId).toBe(canonical)
    expect(first.checkout.modalVisible.value).toBe(true)
    await vi.advanceTimersByTimeAsync(1000)
    expect(history[1].url).toBe(`/api/seckill/v2/2/${hugeId}/requests/${canonical}`)
    expect(first.checkout.request.value?.state).toBe('CONFIRMING')
    first.scope.stop()
    const restored = setup()
    expect(restored.checkout.hasAttempt.value).toBe(true)
    await vi.advanceTimersByTimeAsync(1000)
    expect(history[2].url).toBe(`/api/seckill/v2/2/${hugeId}/requests/${canonical}`)
    expect(restored.checkout.modalVisible.value).toBe(false)
    created = true
    await vi.advanceTimersByTimeAsync(1500)
    expect(restored.checkout.order.value?.requestId).toBe(canonical)
    expect(restored.checkout.modalVisible.value).toBe(true)
  })

  it('drops a payment-attempt association when a different canonical request is adopted', async () => {
    const canonical = '00000000-0000-4000-8000-000000000099'
    const oldPaymentAttempt = '00000000-0000-4000-8000-000000000042'
    vi.spyOn(sessionStorage, 'getItem').mockReturnValueOnce(JSON.stringify({ type: 2, activityId: hugeId,
      requestId: '00000000-0000-4000-8000-000000000001', attemptId: oldPaymentAttempt }))
    routes = (url, init) => url.includes('/mock-payments/') ? { merchantPaymentNo: payment().merchantPaymentNo,
      providerStatus: 'SUCCESS', paidAt: 10000, orderStatus: null, message: '已记录' }
      : url.endsWith('/payments') ? payment()
      : url.includes('/requests') ? request({ requestId: canonical, state: init.method === 'POST' ? 'QUEUING' : 'ORDER_CREATED',
        orderId: init.method === 'POST' ? null : hugeId }) : order({ requestId: canonical })
    const { checkout } = setup()
    await checkout.retry()
    await vi.advanceTimersByTimeAsync(1000)
    await checkout.createPayment()
    await checkout.confirm()
    const confirmation = history.find(h => h.url.includes('/mock-payments/'))!
    expect(JSON.parse(confirmation.init.body as string).attemptId).toBe('00000000-0000-4000-8000-000000000001')
    expect(JSON.parse(confirmation.init.body as string).attemptId).not.toBe(oldPaymentAttempt)
  })

  it.each([{ type: 1, activityId: hugeId }, { type: 2, activityId: '9223372036854775805' },
    { type: 2, activityId: hugeId, requestId: 'invalid-uuid' }])('rejects an invalid canonical receipt association: %j', async association => {
    routes = () => request({ ...association, requestId: association.requestId || '00000000-0000-4000-8000-000000000099', state: 'ORDER_CREATED', orderId: hugeId })
    const first = setup()
    await first.checkout.start(2, hugeId)
    expect(first.checkout.request.value).toBeNull()
    expect(first.checkout.order.value).toBeNull()
    expect(first.checkout.modalVisible.value).toBe(true)
    expect(first.checkout.hasAttempt.value).toBe(true)
    expect(first.checkout.error.value).toContain('凭证')
    expect(history).toHaveLength(1)
    first.scope.stop()
    const restored = setup()
    await restored.checkout.retry()
    expect(JSON.parse(history[1].init.body as string).requestId).toBe('00000000-0000-4000-8000-000000000001')
  })

  it('keeps the UUID and string ID after transport uncertainty and a missing request', async () => {
    let submits = 0
    routes = (url, init) => {
      if (init.method === 'POST') { if (++submits === 1) throw new TypeError('offline'); return request() }
      if (url.includes('/requests/')) throw new Error('请求不存在')
    }
    const { checkout } = setup()
    await checkout.start(2, hugeId)
    const original = JSON.parse(history[0].init.body as string).requestId
    expect(checkout.error.value).toContain('offline')
    expect(checkout.modalVisible.value).toBe(true)
    await vi.advanceTimersByTimeAsync(1000)
    await checkout.retry()
    const submitted = history.filter(h => h.init.method === 'POST')
    expect(submitted.map(h => JSON.parse(h.init.body as string).requestId)).toEqual([original, original])
    expect(submitted[1].url).toBe(`/api/seckill/v2/2/${hugeId}/requests`)
    expect(checkout.request.value?.state).toBe('QUEUING')
  })

  it('opens a waiting dialog before the real order and stops polling on a terminal order', async () => {
    let polls = 0
    routes = (url, init) => init.method === 'POST' ? request() : url.includes('/requests/')
      ? request({ state: 'ORDER_CREATED', orderId: hugeId }) : order({ status: ++polls === 1 ? 'WAIT_PAY' : 'PAID', canPay: polls === 1 })
    const { checkout } = setup()
    await checkout.start(2, hugeId)
    expect(checkout.modalVisible.value).toBe(true)
    await vi.advanceTimersByTimeAsync(1000)
    expect(checkout.order.value?.orderId).toBe(hugeId)
    expect(checkout.modalVisible.value).toBe(true)
    await vi.advanceTimersByTimeAsync(3000)
    expect(checkout.order.value?.status).toBe('PAID')
    const count = history.length
    await vi.advanceTimersByTimeAsync(10000)
    expect(history).toHaveLength(count)
  })

  it('uses server offset and payExpireAt, and gates confirm by server permission', async () => {
    routes = url => url.includes('/payments') ? payment({ canConfirm: false }) : order()
    const { checkout } = setup()
    await checkout.openOrder(hugeId)
    expect(checkout.remainingMs.value).toBe(15000)
    await checkout.createPayment()
    expect(checkout.canConfirm.value).toBe(false)
    await checkout.confirm()
    expect(history.some(h => h.url.includes('/mock-payments/'))).toBe(false)
    await vi.advanceTimersByTimeAsync(16000)
    expect(checkout.remainingMs.value).toBe(0)
    expect(checkout.canConfirm.value).toBe(false)
  })

  it('aborts in-flight work and discards stale results on user switch and unmount', async () => {
    let resolve!: (value: unknown) => void
    routes = () => new Promise(r => { resolve = r })
    const { checkout, session, scope } = setup()
    const opening = checkout.openOrder(hugeId)
    const signal = history[0].init.signal!
    session.value = 'user-b'
    expect(signal.aborted).toBe(true)
    resolve(order())
    await opening
    expect(checkout.order.value).toBeNull()
    expect(checkout.modalVisible.value).toBe(false)
    await vi.advanceTimersByTimeAsync(5000)
    expect(history).toHaveLength(1)
    localStorage.setItem('hm_badminton_token', 'user-b')
    const again = checkout.openOrder(hugeId)
    scope.stop()
    expect(history[1].init.signal?.aborted).toBe(true)
    resolve(order()); await again
    expect(checkout.order.value).toBeNull()
  })

  it('closing the modal keeps order alive; explicit cancellation polls through resource release', async () => {
    let released = false
    routes = (url, init) => url.endsWith('/cancel') ? order({ status: 'CLOSING', canPay: false, releasePending: true })
      : init.method === 'GET' && released ? order({ status: 'CLOSED', canPay: false, releasePending: false }) : order()
    const { checkout } = setup()
    await checkout.openOrder(hugeId)
    checkout.closeModal()
    expect(checkout.modalVisible.value).toBe(false)
    expect(history.some(h => h.url.endsWith('/cancel'))).toBe(false)
    await checkout.openOrder(hugeId)
    await checkout.cancel()
    expect(checkout.order.value?.status).toBe('CLOSING')
    expect(JSON.parse(history.find(h => h.url.endsWith('/cancel'))!.init.body as string)).toEqual({})
    released = true
    await vi.advanceTimersByTimeAsync(3000)
    expect(checkout.order.value?.status).toBe('CLOSED')
    const count = history.length
    await vi.advanceTimersByTimeAsync(10000)
    expect(history).toHaveLength(count)
  })

  it('reuses payment attempt UUID and does not turn provider SUCCESS into order PAID or mail SENT', async () => {
    let confirms = 0
    routes = (url, init) => url.includes('/mock-payments/') ? (++confirms === 1 ? Promise.reject(new TypeError('offline'))
      : { merchantPaymentNo: payment().merchantPaymentNo, providerStatus: 'SUCCESS', paidAt: 10000, orderStatus: null, message: '已记录' })
      : url.includes('/payments') ? payment() : order({ paymentId: hugeId, paymentStatus: 'WAITING', emailStatus: 'WAITING', refundStatus: 'PENDING' })
    const { checkout } = setup()
    await checkout.openOrder(hugeId); await checkout.createPayment()
    await checkout.confirm(); checkout.closeModal(); await checkout.openOrder(hugeId); await checkout.confirm()
    const confirmsSent = history.filter(h => h.url.includes('/mock-payments/'))
    expect(JSON.parse(confirmsSent[0].init.body as string).attemptId).toBe(JSON.parse(confirmsSent[1].init.body as string).attemptId)
    expect(checkout.order.value?.status).toBe('WAIT_PAY')
    expect(checkout.order.value?.emailStatus).toBe('WAITING')
    expect(checkout.order.value?.refundStatus).toBe('PENDING')
    expect(checkout.canConfirm.value).toBe(false)
  })

  it('does not overlap a slow poll and stops request polling on FAILED', async () => {
    let finish!: (value: unknown) => void
    routes = (_, init) => init.method === 'POST' ? request() : new Promise(r => { finish = r })
    const { checkout } = setup()
    await checkout.start(2, hugeId)
    await vi.advanceTimersByTimeAsync(1000)
    await vi.advanceTimersByTimeAsync(10000)
    expect(history).toHaveLength(2)
    finish(request({ state: 'FAILED', reasonCode: 'SOLD_OUT' }))
    await vi.advanceTimersByTimeAsync(0)
    expect(checkout.request.value?.state).toBe('FAILED')
    await vi.advanceTimersByTimeAsync(10000)
    expect(history).toHaveLength(2)
  })

  it('restores the original uncertain request after refresh and isolates another session', async () => {
    routes = () => { throw new TypeError('offline') }
    const first = setup()
    await first.checkout.start(2, hugeId)
    first.scope.stop()
    const restored = setup()
    expect(restored.checkout.hasAttempt.value).toBe(true)
    await restored.checkout.retry()
    expect(JSON.parse(history[1].init.body as string).requestId).toBe('00000000-0000-4000-8000-000000000001')
    restored.session.value = 'another-user'
    expect(restored.checkout.hasAttempt.value).toBe(false)
    expect(restored.checkout.request.value).toBeNull()
  })

  it('loads an existing payment so a closing order can be reconciled without creating a payment', async () => {
    routes = url => url.includes('/payments/') ? payment({ canConfirm: false })
      : order({ status: 'CLOSING', canPay: false, paymentId: hugeId })
    const { checkout } = setup()
    await checkout.openOrder(hugeId)
    expect(checkout.payment.value?.paymentId).toBe(hugeId)
    expect(checkout.canReconcile.value).toBe(true)
    await checkout.reconcile()
    expect(history.some(h => h.url.endsWith('/reconcile') && h.init.body === '{}')).toBe(true)
    expect(checkout.canReconcile.value).toBe(false)
  })

  it('keeps polling a CLOSED order until resource release is confirmed', async () => {
    let reads = 0
    routes = () => order({ status: 'CLOSED', canPay: false, releasePending: ++reads === 1 })
    const { checkout } = setup()
    await checkout.openOrder(hugeId)
    expect(checkout.hasAttempt.value).toBe(true)
    await vi.advanceTimersByTimeAsync(1000)
    expect(checkout.order.value?.releasePending).toBe(false)
    expect(checkout.hasAttempt.value).toBe(false)
    await vi.advanceTimersByTimeAsync(10000)
    expect(history).toHaveLength(2)
  })

  it('slows down polling on a hidden page and stops on logout', async () => {
    vi.stubGlobal('document', { hidden: true })
    routes = () => request()
    const { checkout, session } = setup()
    await checkout.start(2, hugeId)
    await vi.advanceTimersByTimeAsync(9999)
    expect(history).toHaveLength(1)
    await vi.advanceTimersByTimeAsync(1)
    expect(history).toHaveLength(2)
    session.value = ''
    await vi.advanceTimersByTimeAsync(30000)
    expect(history).toHaveLength(2)
    expect(checkout.hasAttempt.value).toBe(false)
  })

  it('honors a longer server request polling hint', async () => {
    routes = () => request({ pollAfterMs: 5000 })
    const { checkout } = setup()
    await checkout.start(2, hugeId)
    await vi.advanceTimersByTimeAsync(4999)
    expect(history).toHaveLength(1)
    await vi.advanceTimersByTimeAsync(1)
    expect(history).toHaveLength(2)
  })

  it('discards an old order page after a session switch', async () => {
    let finish!: (value: unknown) => void
    routes = () => new Promise(r => { finish = r })
    const { checkout, session } = setup()
    const loading = checkout.loadOrders(2)
    session.value = 'user-b'
    expect(history[0].init.signal?.aborted).toBe(true)
    finish({ records: [order()], total: 1, page: 1, size: 20 })
    await loading
    expect(checkout.orders.value[2]).toEqual([])
    expect(checkout.totals.value[2]).toBe(0)
  })

  it('stops polling when authentication expires without discarding the retry identity', async () => {
    routes = () => request()
    const { checkout } = setup()
    await checkout.start(2, hugeId)
    vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({ code: 401, message: '请先登录', data: null }), { status: 401 })))
    await vi.advanceTimersByTimeAsync(1000)
    expect(checkout.error.value).toContain('请先登录')
    expect(checkout.hasAttempt.value).toBe(false)
    const count = vi.mocked(fetch).mock.calls.length
    await vi.advanceTimersByTimeAsync(10000)
    expect(vi.mocked(fetch).mock.calls.length).toBe(count)
    const restored = setup()
    expect(restored.checkout.hasAttempt.value).toBe(true)
  })

  it.each([429, 503])('keeps order uncertain and waits after reconcile HTTP %s', async status => {
    routes = url => url.endsWith('/reconcile') ? new Response(JSON.stringify({ code: status, message: '请稍后重试', data: null }), { status })
      : url.includes('/payments/') ? payment({ status: 'CREATING', canConfirm: false }) : order({ paymentId: hugeId })
    const { checkout } = setup()
    await checkout.openOrder(hugeId)
    await checkout.reconcile()
    expect(checkout.error.value).toBe('请稍后重试')
    expect(checkout.order.value?.status).toBe('WAIT_PAY')
    expect(checkout.canReconcile.value).toBe(false)
    const sent = history.length
    await checkout.reconcile()
    expect(history).toHaveLength(sent)
    await vi.advanceTimersByTimeAsync(3000)
    expect(checkout.canReconcile.value).toBe(true)
  })

  it('fails closed before the next poll if live token changes without reactive session notification', async () => {
    routes = () => request()
    const { checkout } = setup()
    await checkout.start(2, hugeId)
    localStorage.setItem('hm_badminton_token', 'user-b')
    await vi.advanceTimersByTimeAsync(1000)
    expect(history).toHaveLength(1)
    expect(checkout.request.value).toBeNull()
    expect(checkout.hasAttempt.value).toBe(false)
    expect(checkout.error.value).toContain('登录状态已变化')
    await checkout.start(2, hugeId)
    await checkout.openOrder(hugeId)
    await checkout.loadOrders(2)
    expect(history).toHaveLength(1)
  })

  it('discards in-flight results when live token changes before reactive session notification', async () => {
    let finish!: (value: unknown) => void
    routes = () => new Promise(r => { finish = r })
    const { checkout } = setup()
    const opening = checkout.openOrder(hugeId)
    localStorage.setItem('hm_badminton_token', 'user-b')
    finish(order())
    await opening
    expect(checkout.order.value).toBeNull()
    expect(checkout.modalVisible.value).toBe(false)
    expect(history[0].init.signal?.aborted).toBe(true)
    await vi.advanceTimersByTimeAsync(10000)
    expect(history).toHaveLength(1)
  })

  it('disabled feature makes no checkout calls', async () => {
    const { checkout } = setup(false)
    await checkout.start(2, hugeId); await checkout.openOrder(hugeId); await checkout.loadOrders(2)
    expect(history).toHaveLength(0)
  })

  it('uses empty JSON for payment/reconcile and keeps paginated string order IDs', async () => {
    routes = url => url.includes('/orders?') ? { records: [order()], total: 25, page: 2, size: 20 } : payment()
    const page = await seckillApi.orders(2, 2, new AbortController().signal)
    expect(page.records[0].orderId).toBe(hugeId)
    expect(history[0].url).toBe('/api/seckill/v2/orders?type=2&page=2&size=20')
    await seckillApi.createPayment(hugeId)
    await seckillApi.reconcile(hugeId)
    expect(history.slice(1).map(h => h.init.body)).toEqual(['{}', '{}'])
  })
})

it.each([false, true])('closing a known order stops polling and allows another activity (reload=%s)', async (reload) => {
  routes = () => order()
  const first = setup()
  await first.checkout.openOrder(hugeId)
  first.checkout.closeModal()
  expect(first.checkout.hasAttempt.value).toBe(false)
  const count = history.length
  await vi.advanceTimersByTimeAsync(10000)
  expect(history).toHaveLength(count)
  if (reload) first.scope.stop()
  const restored = reload ? setup() : first
  await vi.advanceTimersByTimeAsync(10000)
  expect(history).toHaveLength(count)
  const other = '123'
  routes = (_, init) => request({ activityId: other, requestId: JSON.parse(init.body as string).requestId })
  await restored.checkout.start(2, other)
  expect(restored.checkout.request.value?.activityId).toBe(other)
  expect(history.some(h => h.url.endsWith('/cancel'))).toBe(false)
})

it('closing aborts a slow order poll and ignores its late response before opening another order', async () => {
  let finish!: (value: unknown) => void
  routes = () => order()
  const { checkout } = setup()
  await checkout.openOrder(hugeId)
  routes = () => new Promise(resolve => { finish = resolve })
  await vi.advanceTimersByTimeAsync(1000)
  const oldSignal = history.at(-1)!.init.signal!
  checkout.closeModal()
  expect(oldSignal.aborted).toBe(true)
  routes = () => order({ orderId: '123', activityId: '456' })
  await checkout.openOrder('123')
  finish(order())
  await vi.advanceTimersByTimeAsync(0)
  expect(checkout.order.value?.orderId).toBe('123')
  expect(checkout.modalVisible.value).toBe(true)
})

it('failed reopening preserves the paused order without restarting background requests', async () => {
  routes = () => order()
  const { checkout } = setup()
  await checkout.openOrder(hugeId)
  checkout.closeModal()
  routes = () => Promise.reject(new TypeError('offline'))
  await checkout.openOrder(hugeId)
  const count = history.length
  await vi.advanceTimersByTimeAsync(10000)
  expect(history).toHaveLength(count)
  expect(checkout.hasAttempt.value).toBe(false)
  expect(checkout.modalVisible.value).toBe(false)
})

it('opens immediately while submission is pending and does not reopen after the user dismisses it', async () => {
  let finish!: (value: unknown) => void
  routes = (_, init) => init.method === 'POST' ? new Promise(r => { finish = r }) : order()
  const { checkout } = setup()
  const submitting = checkout.start(2, hugeId)
  expect(checkout.modalVisible.value).toBe(true)
  expect(checkout.order.value).toBeNull()
  checkout.closeModal()
  finish(request({ state: 'ORDER_CREATED', orderId: hugeId }))
  await submitting
  expect(checkout.order.value?.orderId).toBe(hugeId)
  expect(checkout.modalVisible.value).toBe(false)
  expect(checkout.hasAttempt.value).toBe(false)
  const count = history.length
  await vi.advanceTimersByTimeAsync(5000)
  expect(history).toHaveLength(count)
})

it('keeps the dismissed request identity across reload and reopens it only on explicit action', async () => {
  routes = () => request()
  const first = setup()
  await first.checkout.start(2, hugeId, { productName: '羽毛球拍', amount: '99.00' })
  first.checkout.closeModal()
  first.scope.stop()
  const restored = setup()
  expect(restored.checkout.activeActivityId.value).toBe(hugeId)
  expect(restored.checkout.preview.value?.productName).toBe('羽毛球拍')
  await vi.advanceTimersByTimeAsync(1000)
  expect(restored.checkout.modalVisible.value).toBe(false)
  await restored.checkout.openResult()
  expect(restored.checkout.modalVisible.value).toBe(true)
  const posts = history.filter(h => h.init.method === 'POST')
  expect(posts).toHaveLength(2)
  expect(JSON.parse(posts[0].init.body as string).requestId).toBe(JSON.parse(posts[1].init.body as string).requestId)
})

it('production fallback waits at least 60 seconds with jitter even when SSE is unavailable', async () => {
  vi.spyOn(Math, 'random').mockReturnValue(0.5)
  routes = () => request()
  const { checkout } = setup(true, { fallbackMs: 60000, jitterMs: 10000 })
  await checkout.start(2, hugeId)
  await vi.advanceTimersByTimeAsync(64999)
  expect(history).toHaveLength(1)
  await vi.advanceTimersByTimeAsync(1)
  expect(history).toHaveLength(2)
  vi.restoreAllMocks()
})

it('SSE READY and matching changes refresh state and closing aborts the stream', async () => {
  let stream!: ReadableStreamDefaultController<Uint8Array>
  routes = (url, init) => url.endsWith('/events')
    ? new Response(new ReadableStream({ start(c) { stream = c } }), { headers: { 'Content-Type': 'text/event-stream' } })
    : init.method === 'POST' ? request() : url.includes('/requests/') ? request({ state: 'ORDER_CREATED', orderId: hugeId }) : order()
  const { checkout } = setup(true, { eventsEnabled: true, fallbackMs: 60000 })
  await checkout.start(2, hugeId)
  stream.enqueue(new TextEncoder().encode('event: ready\ndata: {}\n\n'))
  await vi.advanceTimersByTimeAsync(200)
  expect(checkout.order.value?.orderId).toBe(hugeId)
  const count = history.length
  stream.enqueue(new TextEncoder().encode('event: seckill.changed\ndata: {"orderId":"other"}\n\n'))
  await vi.advanceTimersByTimeAsync(200)
  expect(history).toHaveLength(count)
  stream.enqueue(new TextEncoder().encode(`event: seckill.changed\ndata: {"orderId":"${hugeId}"}\n\n`))
  await vi.advanceTimersByTimeAsync(200)
  expect(history).toHaveLength(count + 1)
  checkout.closeModal()
  expect(history.find(h => h.url.endsWith('/events'))!.init.signal!.aborted).toBe(true)
  stream.close()
  await vi.advanceTimersByTimeAsync(70000)
  expect(history).toHaveLength(count + 1)
})

it('resource release notification clears the closed-order warning without waiting for fallback', async () => {
  let stream!: ReadableStreamDefaultController<Uint8Array>
  let releasePending = true
  routes = url => url.endsWith('/events')
    ? new Response(new ReadableStream({ start(c) { stream = c } }), { headers: { 'Content-Type': 'text/event-stream' } })
    : order({ status: 'CLOSED', canPay: false, releasePending })
  const { checkout } = setup(true, { eventsEnabled: true, fallbackMs: 60000 })
  await checkout.openOrder(hugeId)
  expect(checkout.order.value?.releasePending).toBe(true)
  releasePending = false
  stream.enqueue(new TextEncoder().encode(`event: seckill.changed\ndata: {"orderId":"${hugeId}"}\n\n`))
  await vi.advanceTimersByTimeAsync(200)
  expect(checkout.order.value?.releasePending).toBe(false)
  expect(history.find(h => h.url.endsWith('/events'))!.init.signal!.aborted).toBe(true)
  const count = history.length
  await vi.advanceTimersByTimeAsync(70000)
  expect(history).toHaveLength(count)
})
