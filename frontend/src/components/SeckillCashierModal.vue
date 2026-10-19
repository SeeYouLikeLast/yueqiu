<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import type { SeckillOrder, SeckillPayment } from '../api/seckill'
const props = defineProps<{ order: SeckillOrder; payment: SeckillPayment | null; busy: boolean; remainingMs: number;
  canPay: boolean; canConfirm: boolean; canReconcile: boolean; error: string; notice: string }>()
const emit = defineEmits(['close', 'create-payment', 'confirm', 'reconcile', 'cancel', 'refresh'])
const panel = ref<HTMLElement | null>(null)
let previousFocus: HTMLElement | null = null
const countdown = computed(() => {
  const seconds = Math.max(0, Math.ceil(props.remainingMs / 1000))
  return `${String(Math.floor(seconds / 60)).padStart(2, '0')}:${String(seconds % 60).padStart(2, '0')}`
})
const orderLabel = computed(() => ({ WAIT_PAY: '待支付', PAID: '已支付', CLOSING: '订单关闭确认中', CLOSED: '已关闭' })[props.order.status])
const mailLabel = computed(() => ({ NOT_CREATED: '未创建', WAITING: '等待发送', SENDING: '发送中', RETRY: '等待重试',
  SENT: '已发送', UNKNOWN: '结果未知，需人工核实', SKIPPED: '已跳过（未提供邮箱）', FAILED: '发送失败' } as Record<string, string>)[props.order.emailStatus] || props.order.emailStatus)
function keyboard(event: KeyboardEvent) {
  if (event.key === 'Escape') { emit('close'); return }
  if (event.key !== 'Tab') return
  const controls = panel.value?.querySelectorAll<HTMLElement>('button:not(:disabled), [tabindex="0"]')
  if (!controls?.length) return
  const first = controls[0], last = controls[controls.length - 1]
  if (event.shiftKey && document.activeElement === first) { event.preventDefault(); last.focus() }
  else if (!event.shiftKey && document.activeElement === last) { event.preventDefault(); first.focus() }
}
onMounted(() => {
  previousFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null
  panel.value?.querySelector('button')?.focus()
})
onBeforeUnmount(() => { previousFocus?.focus() })
</script>
<template>
  <div class="seckill-cashier-mask" @click.self="$emit('close')" @keydown="keyboard">
    <section ref="panel" class="seckill-cashier" role="dialog" aria-modal="true" aria-labelledby="seckill-cashier-title">
      <header>
        <div><small>仅用于演示，无真实扣款</small><h2 id="seckill-cashier-title">模拟收银台</h2></div>
        <button type="button" class="ghost" aria-label="关闭收银台" @click="$emit('close')">关闭</button>
      </header>
      <h3>{{ order.productName }}</h3>
      <p class="cashier-amount">¥{{ order.amount }} <small>{{ order.currency }} · {{ order.quantity }} 件</small></p>
      <dl>
        <dt>订单号</dt><dd>{{ order.orderNo }}</dd>
        <dt>订单状态</dt><dd>{{ orderLabel }}</dd>
        <template v-if="order.status === 'WAIT_PAY'"><dt>付款剩余</dt><dd>{{ countdown }}<small v-if="remainingMs === 0"> · 已到截止时间，等待服务端关单</small></dd></template>
        <dt>交易侧支付</dt><dd>{{ order.paymentStatus || '未创建' }}</dd>
        <template v-if="payment"><dt>模拟渠道状态</dt><dd>{{ payment.providerStatus || '以交易确认结果为准' }} · {{ payment.status }}</dd></template>
      </dl>
      <p v-if="order.status === 'CLOSING'">正在核实付款与关单结果，尚未确认资源释放。</p>
      <p v-if="order.status === 'PAID'" role="status">付款已完成，邮件和退款结果可继续刷新查看。</p>
      <p v-if="order.status === 'CLOSED'" role="status">订单已关闭，已无付款权限。</p>
      <p v-if="order.releasePending" class="cashier-warning">资源释放处理中，请等待恢复完成后再参与。</p>
      <p class="cashier-delivery">邮件投递：{{ mailLabel }}</p>
      <p class="cashier-delivery">退款状态：{{ order.refundStatus || '无' }}</p>
      <p v-if="notice" role="status">{{ notice }}</p>
      <p v-if="error" class="cashier-error" role="alert">{{ error }}</p>
      <div class="cashier-actions">
        <button v-if="canPay && (!payment || payment.status === 'CREATING')" type="button" class="primary" :disabled="busy" @click="$emit('create-payment')">创建 / 查询模拟支付单</button>
        <button v-if="canPay && payment?.status === 'WAITING'" type="button" class="primary" :disabled="busy || !canConfirm" @click="$emit('confirm')">确认模拟付款</button>
        <button v-if="payment" type="button" class="ghost" :disabled="!canReconcile" @click="$emit('reconcile')">主动查单恢复</button>
        <button type="button" class="ghost" :disabled="busy" @click="$emit('refresh')">刷新订单 / 邮件 / 退款</button>
        <button v-if="order.status === 'WAIT_PAY' || order.status === 'CLOSING'" type="button" class="ghost" :disabled="busy" @click="$emit('cancel')">取消订单</button>
      </div>
      <p class="cashier-help">关闭窗口不会取消订单。付款结果以订单状态为准；邮件和退款结果可单独刷新查看。</p>
    </section>
  </div>
</template>
<style scoped>
.seckill-cashier-mask { position: fixed; inset: 0; z-index: 120; background: #12251b99; display: grid; place-items: center; padding: 16px; }
.seckill-cashier { width: min(100%, 460px); max-height: 90dvh; overflow-y: auto; border-radius: 20px; padding: 24px; background: white; color: #193c2c; box-shadow: 0 16px 60px #0003; }
header { display: flex; align-items: start; justify-content: space-between; gap: 12px; }
h2 { margin: 5px 0 20px; } h3 { margin: 0; } p { line-height: 1.6; }
small { color: #64766b; font-size: 12px; }
.cashier-amount { font-size: 28px; font-weight: 700; margin: 12px 0; }
dl { display: grid; grid-template-columns: 96px minmax(0, 1fr); gap: 10px; font-size: 13px; }
dt { color: #64766b; } dd { margin: 0; overflow-wrap: anywhere; }
.cashier-actions { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 20px; }
.cashier-actions button { min-height: 40px; }
.cashier-help { font-size: 12px; color: #64766b; margin-bottom: 0; }
.cashier-error { color: #b42318; } .cashier-warning { color: #996800; } .cashier-delivery { font-size: 13px; margin: 8px 0; }
</style>
