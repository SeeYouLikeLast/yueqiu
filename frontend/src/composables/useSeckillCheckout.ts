import { connectSeckillEvents } from './useSeckillEvents'
import { computed, onScopeDispose, ref, watch, type Ref } from 'vue'
import { ApiError, getToken } from '../api/client'
import { seckillApi, type SeckillOrder, type SeckillPayment, type SeckillRequest, type SeckillType } from '../api/seckill'

type ProductPreview = { productName: string; amount: string }
type Attempt = { type: SeckillType; activityId: string; requestId: string; attemptId?: string; paused?: boolean; dismissed?: boolean; preview?: ProductPreview }
const finishedOrder = (o: SeckillOrder) => ['PAID', 'CLOSED'].includes(o.status) && !o.releasePending
const finishedRequest = (r: SeckillRequest) => ['FAILED', 'CLOSED'].includes(r.state) && !r.releasePending

export function useSeckillCheckout(session: Ref<string>, options: { enabled: boolean; eventsEnabled?: boolean; fallbackMs?: number; jitterMs?: number; onAuthExpired?: () => void }) {
  const request = ref<SeckillRequest | null>(null)
  const order = ref<SeckillOrder | null>(null)
  const payment = ref<SeckillPayment | null>(null)
  const modalVisible = ref(false)
  const busy = ref(false)
  const error = ref('')
  const notice = ref('')
  const providerConfirmed = ref(false)
  const hasAttempt = ref(false)
  const activeActivityId = ref('')
  const preview = ref<ProductPreview | null>(null)
  const waitingSince = ref(Date.now())
  const orders = ref<Record<SeckillType, SeckillOrder[]>>({ 1: [], 2: [] })
  const totals = ref<Record<SeckillType, number>>({ 1: 0, 2: 0 })
  const pages = ref<Record<SeckillType, number>>({ 1: 1, 2: 1 })
  const ordersLoading = ref<Record<SeckillType, boolean>>({ 1: false, 2: false })
  const ordersError = ref('')
  const now = ref(Date.now())
  const waitingLong = computed(() => !order.value && now.value - waitingSince.value >= 10000)
  const offset = ref<number | null>(null)
  const reconcileAfter = ref(0)
  const remainingMs = computed(() => order.value ? Math.max(0, order.value.payExpireAt - (now.value + (offset.value ?? 0))) : 0)
  const canPay = computed(() => order.value?.status === 'WAIT_PAY' && order.value.canPay && remainingMs.value > 0)
  const canConfirm = computed(() => Boolean(!providerConfirmed.value && canPay.value && payment.value?.canConfirm && payment.value.cashierMode === 'MOCK'
    && payment.value.status === 'WAITING' && payment.value.providerStatus !== 'SUCCESS'))
  const canReconcile = computed(() => Boolean(payment.value && now.value >= reconcileAfter.value && !busy.value))
  let attempt: Attempt | null = null
  let persistedKey = ''
  let disposed = false
  let dismissed = false
  let authRejected = false
  let sessionVersion = 0
  let operationVersion = 0
  let controller: AbortController | null = null
  const listControllers = new Map<SeckillType, AbortController>()
  let pollTimer: ReturnType<typeof setTimeout> | undefined
  let clockTimer: ReturnType<typeof setInterval> | undefined
  const fallbackMs = Math.max(1000, options.fallbackMs ?? 60000)
  const jitterMs = Math.max(0, options.jitterMs ?? 10000)
  let stopEvents: (() => void) | null = null
  let eventTimer: ReturnType<typeof setTimeout> | undefined
  let dirty = false
  function stopNotifications() {
    stopEvents?.(); stopEvents = null; clearTimeout(eventTimer); eventTimer = undefined; dirty = false
  }
  function eventRefresh() {
    if (eventTimer !== undefined || !dirty) return
    eventTimer = setTimeout(() => {
      eventTimer = undefined
      if (!liveSession() || !needsPoll()) return
      // 等当前查询/付款结束后再合并刷新，避免连续通知反复中断慢请求。
      if (busy.value || controller) return
      dirty = false; void refresh(true)
    }, 200)
  }
  function ensureEvents() {
    if (options.eventsEnabled === false || stopEvents || !liveSession() || !needsPoll()) return
    stopEvents = connectSeckillEvents(session.value, (event, data) => {
      if (!liveSession() || !needsPoll()) return
      const change = data as { requestId?: string; orderId?: string } | null
      if (event === 'ready' || (event === 'seckill.changed' && change &&
          ((attempt && change.requestId === attempt.requestId) || (order.value && change.orderId === order.value.orderId)))) {
        dirty = true; eventRefresh()
      }
    }, expireSession)
  }
  let delay = 1000

  function liveSession() {
    if (disposed || authRejected || !options.enabled || !session.value) return false
    if (getToken() === session.value) return true
    // 7、跨标签页的 token 可能先于响应式登录变量变化；v2 在每个边界失败关闭，不能借新身份续发旧请求。
    reset(); authRejected = true
    error.value = '登录状态已变化，请刷新页面后继续核实秒杀结果'
    return false
  }

  // 1、本地只存请求身份；令牌指纹用于隔离标签页内的不同会话，订单/付款真相始终重新读取。
  function storageKey(value: string) {
    let hash = 2166136261
    for (const char of value) hash = Math.imul(hash ^ char.charCodeAt(0), 16777619)
    return `hm_seckill_v2_attempt_${(hash >>> 0).toString(16)}`
  }
  function persist() {
    hasAttempt.value = Boolean(attempt && !attempt.paused)
    if (attempt) { activeActivityId.value = attempt.activityId; preview.value = attempt.preview ?? preview.value }
    try {
      if (attempt) sessionStorage.setItem(persistedKey, JSON.stringify(attempt))
      else sessionStorage.removeItem(persistedKey)
    } catch { /* 隐私模式禁用存储时，当前页面仍保留原 UUID。 */ }
  }
  function syncClock(serverTime: number) {
    now.value = Date.now()
    // 2、旧快照不能把已经流逝的付款时间加回来；关单检查抖动不参与付款倒计时。
    offset.value = Math.max(offset.value ?? -Infinity, serverTime - now.value)
  }
  function stopPoll() {
    if (pollTimer !== undefined) clearTimeout(pollTimer)
    pollTimer = undefined
  }
  function needsPoll() {
    if (attempt?.paused) return false
    return order.value ? modalVisible.value && !finishedOrder(order.value) : Boolean(attempt && (!request.value || !finishedRequest(request.value)))
  }
  function schedule() {
    stopPoll()
    if (!liveSession() || !needsPoll()) { stopNotifications(); return }
    ensureEvents(); eventRefresh()
    const serverHint = order.value ? 0 : (request.value?.pollAfterMs ?? 1000)
    const wait = Math.max(fallbackMs + Math.floor(Math.random() * jitterMs), delay, serverHint, typeof document !== 'undefined' && document.hidden ? 10000 : 0)
    pollTimer = setTimeout(() => { void refresh(true) }, wait)
  }
  type Operation = { signal: AbortSignal; check: () => void }
  async function run(work: (op: Operation) => Promise<void>, background = false) {
    if (!liveSession() || (background && busy.value)) return
    stopPoll()
    controller?.abort()
    const own = controller = new AbortController()
    const version = ++operationVersion
    const owner = sessionVersion
    const check = () => {
      if (own.signal.aborted || owner !== sessionVersion || version !== operationVersion || !liveSession()) throw new DOMException('Aborted', 'AbortError')
    }
    if (!background) busy.value = true
    error.value = ''
    try { await work({ signal: own.signal, check }) }
    catch (e) {
      if (!own.signal.aborted && owner === sessionVersion && version === operationVersion && liveSession()) {
        if (e instanceof ApiError && e.status === 401) expireSession()
        else error.value = e instanceof Error ? e.message : '秒杀状态读取失败，请重试原请求'
      }
    } finally {
      if (owner === sessionVersion && version === operationVersion && !disposed) {
        if (!background) busy.value = false
        controller = null
        schedule()
      }
    }
  }
  function acceptOrder(value: SeckillOrder) {
    syncClock(value.serverTime)
    order.value = value
    // 10、终态交易结果使旧收银快照失效；清除旧展示，不由订单状态伪造渠道事实。
    if (['PAID', 'CLOSED'].includes(value.status)) { payment.value = null; notice.value = '' }
    orders.value[value.type] = orders.value[value.type].map(o => o.orderId === value.orderId ? value : o)
    if (finishedOrder(value)) { attempt = null; persist() }
    // 订单已确认即解除隐藏窗口的全局阻塞，即使后续支付快照查询暂时失败。
    else if (attempt && dismissed) { attempt.paused = true; persist() }
  }
  async function readOrder(id: string, op: Operation) {
    const value = await seckillApi.order(id, op.signal); op.check()
    acceptOrder(value)
    if (value.paymentId && !['PAID', 'CLOSED'].includes(value.status)) {
      const snapshot = await seckillApi.payment(value.paymentId, op.signal); op.check()
      payment.value = snapshot; syncClock(snapshot.serverTime)
    }
  }
  async function acceptRequest(value: SeckillRequest, op: Operation) {
    op.check()
    if (!attempt || value.type !== attempt.type || value.activityId !== attempt.activityId ||
      typeof value.requestId !== 'string' || !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(value.requestId)) {
      throw new Error('秒杀请求凭证与当前活动不一致，请重试原请求')
    }
    if (value.requestId !== attempt.requestId) {
      // 9、同一用户/活动的 EXISTING_OWNER 可能指向另一 UUID；校验关联后采用服务端规范身份，并丢弃旧付款尝试的绑定。
      attempt = { type: attempt.type, activityId: attempt.activityId, requestId: value.requestId, dismissed: attempt.dismissed, preview: attempt.preview }
      payment.value = null; providerConfirmed.value = false; notice.value = ''
      persist()
    }
    request.value = value
    syncClock(value.serverTime)
    delay = Math.min(3000, Math.max(delay, 1000, value.pollAfterMs))
    if (value.state === 'ORDER_CREATED' && value.orderId) {
      await readOrder(value.orderId, op)
      op.check()
      showCreatedOrder()
    } else if (finishedRequest(value)) { attempt = null; persist() }
  }
  function showCreatedOrder() {
    // 关闭排队窗口后只完成结果确认，不强制弹回；成单后暂停后台查询。
    if (dismissed) { if (attempt) { attempt.paused = true; persist() } }
    else modalVisible.value = true
  }
  async function refresh(background = false) {
    await run(async op => {
      if (order.value) await readOrder(order.value.orderId, op)
      else if (request.value?.state === 'ORDER_CREATED' && request.value.orderId) {
        await readOrder(request.value.orderId, op); op.check(); showCreatedOrder()
      } else if (attempt) {
        const a = attempt
        const value = await seckillApi.request(a.type, a.activityId, a.requestId, op.signal); op.check()
        await acceptRequest(value, op)
      }
      delay = Math.min(3000, delay + 500)
    }, background)
  }
  async function retry() {
    if (order.value || request.value?.state === 'ORDER_CREATED') return refresh()
    if (!attempt) return
    const a = attempt
    await run(async op => {
      // 3、404、超时和断网都不证明原提交失败；重发原 UUID，禁止自动开启另一笔购买。
      let value: SeckillRequest
      try { value = await seckillApi.submit(a.type, a.activityId, a.requestId, op.signal) }
      catch (e) {
        op.check()
        // 8、当前提交接口的 409/code409 均拒绝本次活动身份（过期、售罄或身份冲突）。只解除客户端绑定，不推断服务端资源已释放。
        //    查请求的 404、提交的 404/503、传输异常均保留原 UUID；其他支付/关单接口的 409 也不走此分支。
        if (e instanceof ApiError && e.status === 409 && e.code === 409) {
          attempt = null; request.value = null; persist()
        }
        throw e
      }
      op.check()
      await acceptRequest(value, op)
    })
  }
  async function start(type: SeckillType, activityId: string, product?: ProductPreview) {
    if (!liveSession() || busy.value) return
    if ((attempt && !attempt.paused) || (modalVisible.value && order.value && !finishedOrder(order.value))) {
      error.value = '请先处理当前秒杀请求或订单，再开始新的抢购'
      return
    }
    order.value = null; payment.value = null; request.value = null; notice.value = ''; modalVisible.value = true; providerConfirmed.value = false
    preview.value = product ?? null; waitingSince.value = Date.now()
    dismissed = false
    offset.value = null; delay = 1000
    attempt = { type, activityId, requestId: crypto.randomUUID(), preview: product }; persist()
    await retry()
  }
  async function openOrder(id: string) {
    if (!liveSession()) return
    if (attempt && !attempt.paused && (!order.value || order.value.orderId !== id)) {
      error.value = '请先查询当前秒杀请求，再打开其他订单'; return
    }
    const same = order.value?.orderId === id
    const saved = attempt
    if (!same) { payment.value = null; request.value = null; notice.value = ''; offset.value = null; providerConfirmed.value = false }
    await run(async op => {
      await readOrder(id, op); op.check()
      if (order.value && !finishedOrder(order.value) && (!attempt || attempt.paused)) {
        attempt = saved?.requestId === order.value.requestId
          ? { ...saved, paused: false, dismissed: false }
          : { type: order.value.type, activityId: order.value.activityId, requestId: order.value.requestId }
        persist()
      }
      modalVisible.value = true
      dismissed = false
    })
  }
  async function createPayment() {
    if (!liveSession() || !canPay.value || !order.value || busy.value) return
    const id = order.value.orderId
    await run(async op => {
      const value = await seckillApi.createPayment(id, op.signal); op.check()
      payment.value = value; syncClock(value.serverTime)
    })
  }
  async function confirm() {
    if (!liveSession() || !canPay.value || !order.value || busy.value) return
    const current = order.value
    await run(async op => {
      if (!payment.value || payment.value.status === 'CREATING') {
        const value = await seckillApi.createPayment(current.orderId, op.signal); op.check()
        payment.value = value; syncClock(value.serverTime)
      }
      op.check()
      if (!canConfirm.value || !payment.value || payment.value.orderId !== current.orderId || order.value?.orderId !== current.orderId) {
        notice.value = '付款结果确认中，请稍后刷新状态；如长时间未更新，可在订单详情中核实付款。'
        return
      }
      const selected = payment.value
      if (!attempt) attempt = { type: current.type, activityId: current.activityId, requestId: current.requestId }
      attempt.attemptId ??= crypto.randomUUID(); persist()
      const attemptId = attempt.attemptId
      const value = await seckillApi.confirm(selected.merchantPaymentNo, attemptId, op.signal); op.check()
      // 4、渠道 SUCCESS 只是收款事实；订单 PAID、邮件、退款各自按服务端快照呈现。
      notice.value = value.message
      providerConfirmed.value = value.providerStatus === 'SUCCESS'
      payment.value = { ...selected, providerStatus: value.providerStatus }
      await readOrder(selected.orderId, op)
    })
  }
  async function cancel() {
    if (!liveSession() || !order.value || !['WAIT_PAY', 'CLOSING'].includes(order.value.status) || busy.value) return
    const id = order.value.orderId
    await run(async op => {
      const value = await seckillApi.cancel(id, op.signal); op.check()
      acceptOrder(value)
    })
  }
  async function reconcile() {
    if (!liveSession() || !canReconcile.value || !payment.value) return
    const selected = payment.value
    // 5、限流按当前用户计算；失败/429 也保留冷却，查单 GET 与主动恢复分别处理。
    reconcileAfter.value = Date.now() + 3000
    await run(async op => {
      const value = await seckillApi.reconcile(selected.paymentId, op.signal); op.check()
      payment.value = value; syncClock(value.serverTime)
      await readOrder(selected.orderId, op)
    })
  }
  async function loadOrders(type: SeckillType, page = 1) {
    if (!liveSession()) return
    listControllers.get(type)?.abort()
    const own = new AbortController(); listControllers.set(type, own)
    const version = sessionVersion
    ordersLoading.value[type] = true; ordersError.value = ''
    try {
      const result = await seckillApi.orders(type, page, own.signal)
      if (own.signal.aborted || version !== sessionVersion || !liveSession()) return
      orders.value[type] = [...new Map(result.records.map(o => [o.orderId, o])).values()]
      totals.value[type] = result.total; pages.value[type] = result.page
    } catch (e) {
      if (!own.signal.aborted && version === sessionVersion && liveSession()) {
        if (e instanceof ApiError && e.status === 401) expireSession()
        else ordersError.value = e instanceof Error ? e.message : '秒杀订单加载失败'
      }
    } finally {
      if (listControllers.get(type) === own) { listControllers.delete(type); ordersLoading.value[type] = false }
    }
  }
  function reset() {
    dismissed = false; activeActivityId.value = ''; preview.value = null; waitingSince.value = Date.now()
    sessionVersion++; operationVersion++; stopNotifications(); stopPoll(); controller?.abort(); controller = null
    listControllers.forEach(c => c.abort()); listControllers.clear()
    if (clockTimer !== undefined) clearInterval(clockTimer)
    clockTimer = undefined
    request.value = null; order.value = null; payment.value = null; modalVisible.value = false; busy.value = false
    orders.value = { 1: [], 2: [] }; totals.value = { 1: 0, 2: 0 }; pages.value = { 1: 1, 2: 1 }
    ordersLoading.value = { 1: false, 2: false }; ordersError.value = ''; error.value = ''; notice.value = ''; providerConfirmed.value = false
    attempt = null; hasAttempt.value = false; offset.value = null; reconcileAfter.value = 0; delay = 1000
  }
  function closeModal() {
    dismissed = true
    modalVisible.value = false
    if (attempt) { attempt.dismissed = true; persist() }
    // 11、成单后关闭仅暂停客户端跟踪，不取消订单、不释放库存；未决请求仍按原 UUID 恢复。
    if (!order.value) return
    stopNotifications(); stopPoll(); operationVersion++; controller?.abort(); controller = null; busy.value = false
    if (attempt) attempt.paused = true
    persist()
    error.value = ''
  }
  async function openResult() {
    if (!liveSession()) return
    dismissed = false
    if (attempt) { attempt.dismissed = false; attempt.paused = false; persist() }
    modalVisible.value = true
    if (!busy.value) await retry()
  }
  function expireSession() {
    // 6、401 停止所有当前会话工作；不删除未决请求凭证，重新认证后可按原 UUID 核实。
    reset(); authRejected = true
    options.onAuthExpired?.()
    error.value = '请先登录后继续核实秒杀结果'
  }
  watch(session, value => {
    reset(); authRejected = false
    if (!options.enabled || !value) return
    persistedKey = storageKey(value)
    try {
      const saved = JSON.parse(sessionStorage.getItem(persistedKey) || 'null') as Attempt | null
      if (saved && [1, 2].includes(saved.type) && typeof saved.activityId === 'string' && typeof saved.requestId === 'string') attempt = saved
    } catch { /* 损坏的本地记录不能构造订单；用户仍可从服务端订单列表恢复。 */ }
    hasAttempt.value = Boolean(attempt && !attempt.paused)
    activeActivityId.value = attempt?.activityId ?? ''; preview.value = attempt?.preview ?? null
    dismissed = Boolean(attempt?.dismissed)
    clockTimer = setInterval(() => { now.value = Date.now() }, 1000)
    if (attempt) schedule()
  }, { immediate: true, flush: 'sync' })
  onScopeDispose(() => { disposed = true; reset() })
  return { request, order, payment, modalVisible, busy, error, notice, hasAttempt, activeActivityId, preview, waitingLong, remainingMs, canPay, canConfirm, canReconcile,
    orders, totals, pages, ordersLoading, ordersError, start, retry, openOrder, refresh, createPayment, confirm, cancel, reconcile, loadOrders,
    closeModal, openResult }
}
