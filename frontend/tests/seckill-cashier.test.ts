import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'
import { expect, it } from 'vitest'
import SeckillCashierModal from '../src/components/SeckillCashierModal.vue'

const order = { orderId: '9223372036854775806', orderNo: 'SK9223372036854775806', requestId: 'uuid', type: 2 as const,
  activityId: '22', productId: '33', inventoryId: null, productName: '羽毛球拍', quantity: 1, amount: '99.00', currency: 'CNY',
  status: 'CLOSING' as const, payExpireAt: 25000, paidAt: null, closedAt: null, closeReason: null, canPay: false,
  paymentId: null, paymentStatus: 'WAITING', refundStatus: 'PENDING', emailStatus: 'UNKNOWN', releasePending: true, createdAt: 10000, serverTime: 10000 }
it.each(['PAID', 'CLOSED'] as const)('renders %s without an outstanding payment countdown', async status => {
  const html = await renderToString(createSSRApp(SeckillCashierModal, { order: { ...order, status }, payment: null,
    busy: false, remainingMs: 65000, canPay: false, canConfirm: false, canReconcile: false, error: '', notice: '' }))
  expect(html).not.toContain('付款剩余')
  expect(html).not.toContain('01:05')
  expect(html).toContain(status === 'PAID' ? '付款已完成' : '订单已关闭')
})
it('renders closing/release pending and mail/refund as separate facts, without offering payment', async () => {
  const html = await renderToString(createSSRApp(SeckillCashierModal, { order, payment: null, busy: false,
    remainingMs: 0, canPay: false, canConfirm: false, canReconcile: false, error: '', notice: '' }))
  expect(html).toContain('模拟收银台')
  expect(html).toContain('订单关闭确认中')
  expect(html).toContain('资源释放处理中')
  expect(html).toContain('邮件投递：')
  expect(html).toContain('结果未知，需人工核实')
  expect(html).toContain('退款状态：')
  expect(html).toContain('PENDING')
  expect(html).toContain('关闭窗口不会取消订单')
  expect(html).not.toContain('确认模拟付款</button>')
})
it('shows server-derived countdown and complete string order ID for a payable order', async () => {
  const html = await renderToString(createSSRApp(SeckillCashierModal, { order: { ...order, status: 'WAIT_PAY', canPay: true, releasePending: false },
    payment: null, busy: false, remainingMs: 65000, canPay: true, canConfirm: false, canReconcile: false, error: '', notice: '' }))
  expect(html).toContain('01:05')
  expect(html).toContain('9223372036854775806')
  expect(html).toContain('创建 / 查询模拟支付单')
})
