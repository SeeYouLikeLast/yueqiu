import { api, type PageResult } from './client'

// v2 的 bigint 和金额只作为字符串传递，不进入旧版数字 ID 模型。
export type SeckillType = 1 | 2
export type SeckillActivity = {
  activityId: string; type: SeckillType; productId: string; inventoryId: string | null
  productName: string; coverUrl: string | null; seckillPrice: string; startAt: number; endAt: number
  flowVersion: 2; purchasable: boolean; serviceDate: string | null; startTime: string | null; endTime: string | null
}
export type SeckillRequest = {
  requestId: string; type: SeckillType; activityId: string
  state: 'QUEUING' | 'CONFIRMING' | 'ORDER_CREATED' | 'FAILED' | 'CLOSED'
  orderId: string | null; reasonCode: string | null; admissionExpireAt: number
  pollAfterMs: number; serverTime: number; releasePending: boolean
}
export type SeckillOrder = {
  orderId: string; orderNo: string; requestId: string; type: SeckillType; activityId: string; productId: string
  inventoryId: string | null; productName: string; quantity: number; amount: string; currency: string
  status: 'WAIT_PAY' | 'PAID' | 'CLOSING' | 'CLOSED'; payExpireAt: number; paidAt: number | null
  closedAt: number | null; closeReason: string | null; canPay: boolean; paymentId: string | null
  paymentStatus: string | null; refundStatus: string | null; emailStatus: string; releasePending: boolean
  createdAt: number; serverTime: number
}
export type SeckillPayment = {
  paymentId: string; orderId: string; merchantPaymentNo: string; amount: string; currency: string
  status: string; providerStatus: string | null; expireAt: number; paidAt: number | null
  canConfirm: boolean; cashierMode: string; serverTime: number
}
export type MockPayResult = {
  merchantPaymentNo: string; providerStatus: string; paidAt: number | null; orderStatus: string | null; message: string
}
const pathId = (id: string) => encodeURIComponent(id)
const get = (signal?: AbortSignal): RequestInit => ({ method: 'GET', signal })
const post = (body: object, signal?: AbortSignal): RequestInit => ({ method: 'POST', body: JSON.stringify(body), signal })
export const seckillApi = {
  activities(type: SeckillType, filters: { sport?: string; categoryId?: string } = {}, signal?: AbortSignal) {
    const query = new URLSearchParams()
    if (filters.sport) query.set('sport', filters.sport)
    if (filters.categoryId) query.set('categoryId', filters.categoryId)
    return api<SeckillActivity[]>(`/seckill/v2/activities/${type}?${query}`, get(signal))
  },
  submit: (type: SeckillType, activityId: string, requestId: string, signal?: AbortSignal) =>
    api<SeckillRequest>(`/seckill/v2/${type}/${pathId(activityId)}/requests`, post({ requestId }, signal)),
  request: (type: SeckillType, activityId: string, requestId: string, signal?: AbortSignal) =>
    api<SeckillRequest>(`/seckill/v2/${type}/${pathId(activityId)}/requests/${pathId(requestId)}`, get(signal)),
  order: (orderId: string, signal?: AbortSignal) => api<SeckillOrder>(`/seckill/v2/orders/${pathId(orderId)}`, get(signal)),
  orders: (type: SeckillType, page = 1, signal?: AbortSignal) =>
    api<PageResult<SeckillOrder>>(`/seckill/v2/orders?type=${type}&page=${page}&size=20`, get(signal)),
  createPayment: (orderId: string, signal?: AbortSignal) =>
    api<SeckillPayment>(`/seckill/v2/orders/${pathId(orderId)}/payments`, post({}, signal)),
  payment: (paymentId: string, signal?: AbortSignal) => api<SeckillPayment>(`/seckill/v2/payments/${pathId(paymentId)}`, get(signal)),
  reconcile: (paymentId: string, signal?: AbortSignal) => api<SeckillPayment>(`/seckill/v2/payments/${pathId(paymentId)}/reconcile`, post({}, signal)),
  cancel: (orderId: string, signal?: AbortSignal) => api<SeckillOrder>(`/seckill/v2/orders/${pathId(orderId)}/cancel`, post({}, signal)),
  confirm: (merchantPaymentNo: string, attemptId: string, signal?: AbortSignal) =>
    api<MockPayResult>(`/mock-payments/${pathId(merchantPaymentNo)}/confirm`, post({ attemptId }, signal))
}
