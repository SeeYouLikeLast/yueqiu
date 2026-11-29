<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import type { SeckillOrder, SeckillPayment } from '../api/seckill'
const props = defineProps<{ order: SeckillOrder | null; preview?: { productName: string; amount: string } | null; cover?: string; failed?: boolean; waitingLong?: boolean; reason?: string | null; releasing?: boolean; payment: SeckillPayment | null; busy: boolean; remainingMs: number;
  canPay: boolean; canConfirm: boolean; canReconcile: boolean; error: string; notice: string }>()
const emit = defineEmits(['close', 'confirm', 'reconcile', 'cancel', 'refresh', 'retry'])
const panel = ref<HTMLElement | null>(null)
const cancelling = ref(false)
const cancelButton = ref<HTMLButtonElement | null>(null)
const keepButton = ref<HTMLButtonElement | null>(null)
async function toggleCancel(value: boolean) {
  cancelling.value = value
  await nextTick()
  ;(value ? keepButton.value : cancelButton.value)?.focus()
}
let previousFocus: HTMLElement | null = null
const countdown = computed(() => {
  const seconds = Math.max(0, Math.ceil(props.remainingMs / 1000))
  return `${String(Math.floor(seconds / 60)).padStart(2, '0')}:${String(seconds % 60).padStart(2, '0')}`
})
const orderLabel = computed(() => ({ WAIT_PAY: '待支付', PAID: '已支付', CLOSING: '订单关闭确认中', CLOSED: '已关闭' })[props.order?.status ?? 'WAIT_PAY'])
const mailLabel = computed(() => ({ NOT_CREATED: '未创建', WAITING: '等待发送', SENDING: '发送中', RETRY: '等待重试',
  SENT: '已发送', UNKNOWN: '结果未知，需人工核实', SKIPPED: '已跳过（未提供邮箱）', FAILED: '发送失败' } as Record<string, string>)[(props.order?.emailStatus ?? '')] || (props.order?.emailStatus ?? ''))
const failureReason = computed(() => props.error || ({ SOLD_OUT: '商品已售罄', ACTIVITY_WINDOW_CLOSED: '活动已结束', ACTIVITY_NOT_OPEN: '活动暂未开放', ADMISSION_EXPIRED: '排队已超时，请重新参与' } as Record<string, string>)[props.reason || ''] || '本次未能抢购成功，请查看其他活动')
function keyboard(event: KeyboardEvent) {
  if (event.key === 'Escape') { emit('close'); return }
  if (event.key !== 'Tab') return
  const controls = Array.from(panel.value?.querySelectorAll<HTMLElement>('button:not(:disabled), summary, [tabindex="0"]') || []).filter(el => !el.closest('details:not([open])') || el.tagName === 'SUMMARY')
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
    <section ref="panel" class="seckill-cashier" role="dialog" aria-modal="true" aria-labelledby="seckill-cashier-title" :aria-busy="busy">
      <header>
        <div><small class="cashier-eyebrow">模拟支付 · 无真实扣款</small><h2 id="seckill-cashier-title">{{ order ? '模拟收银台' : '确认订单' }}</h2></div>
        <button type="button" class="cashier-close" aria-label="关闭收银台" @click="$emit('close')">×</button>
      </header>
      <div class="cashier-summary">
        <span class="cashier-status">{{ order ? orderLabel : failed ? '未能完成抢购' : '订单确认中' }}</span>
        <img v-if="cover" class="cashier-cover" :src="cover" :alt="order?.productName || preview?.productName || '商品'" />
        <h3>{{ order?.productName || preview?.productName || '秒杀商品' }}</h3>
        <p v-if="order || preview" class="cashier-amount"><span>¥</span>{{ order?.amount || preview?.amount }}</p>
        <small>{{ order?.quantity || 1 }} 件 · {{ order?.currency || 'CNY' }}</small>
      </div>
      <template v-if="order">
      <p v-if="order.status === 'WAIT_PAY'" class="cashier-countdown">付款剩余 <strong>{{ countdown }}</strong><small v-if="remainingMs === 0"> · 等待服务端关单</small></p>
      <p v-if="order.status === 'CLOSING'" role="status">正在核实付款与关单结果，请稍候。</p>
      <p v-if="order.status === 'PAID'" role="status">付款已完成，祝你运动愉快。</p>
      <p v-if="order.status === 'CLOSED'" role="status">订单已关闭，已无付款权限。</p>
      <p v-if="order.releasePending" class="cashier-warning">资源释放处理中，请等待恢复完成后再参与。</p>
      <p v-if="notice" class="cashier-notice" role="status">{{ notice }}</p>
      <div v-if="error" class="cashier-error" role="alert">{{ error }}<button type="button" :disabled="busy" @click="$emit('refresh')">刷新状态</button></div>
      <button v-if="canPay" type="button" class="cashier-pay" :disabled="busy || (!!payment && payment.status !== 'CREATING' && !canConfirm)" @click="$emit('confirm')">{{ busy ? '正在确认，请稍候…' : payment && payment.status !== 'CREATING' && !canConfirm ? '付款结果确认中' : '确认模拟付款' }}</button>
      <button v-else-if="order.status === 'PAID' || order.status === 'CLOSED'" type="button" class="cashier-pay" @click="$emit('close')">完成</button>
      <details class="cashier-details">
        <summary>订单详情与帮助</summary>
        <dl>
          <dt>订单号</dt><dd>{{ order.orderNo }}</dd>
          <dt>订单状态</dt><dd>{{ orderLabel }}</dd>
          <dt>支付状态</dt><dd>{{ order.paymentStatus || '尚未付款' }}</dd>
          <template v-if="payment"><dt>渠道状态</dt><dd>{{ payment.providerStatus || '待确认' }} · {{ payment.status }}</dd></template>
        </dl>
        <p v-if="order.status === 'PAID'" class="cashier-delivery">邮件投递：{{ mailLabel }}</p>
        <p v-if="order.refundStatus && order.refundStatus !== 'NONE' && order.refundStatus !== 'NOT_CREATED'" class="cashier-delivery">退款状态：{{ order.refundStatus }}</p>
        <div class="cashier-recovery">
          <button type="button" :disabled="busy" @click="$emit('refresh')">刷新状态</button>
          <button v-if="payment" type="button" :disabled="!canReconcile" @click="$emit('reconcile')">核实付款结果</button>
        </div>
        <p class="cashier-help">付款结果以订单状态为准。如支付后状态未更新，可核实付款结果。</p>
      </details>
      <div v-if="order.status === 'WAIT_PAY' || order.status === 'CLOSING'" class="cashier-cancel">
        <template v-if="cancelling">
          <p>确认取消这笔订单？取消后将无法继续付款。</p>
          <button ref="keepButton" type="button" :disabled="busy" @click="toggleCancel(false)">保留订单</button>
          <button type="button" class="cashier-danger" :disabled="busy" @click="cancelling = false; $emit('cancel')">确认取消</button>
        </template>
        <button v-else ref="cancelButton" type="button" :disabled="busy" @click="toggleCancel(true)">取消订单</button>
      </div>
      <p class="cashier-help cashier-footer">关闭窗口不会取消订单</p>
      </template>
      <div v-else class="cashier-progress" aria-live="polite">
        <template v-if="failed">
          <p class="progress-title">{{ failureReason }}</p>
          <p v-if="releasing" class="cashier-help">库存恢复处理中，请稍后再试。</p>
          <button type="button" class="cashier-pay" @click="$emit('close')">返回商城</button>
        </template>
        <template v-else-if="error">
          <p class="progress-title">结果暂未确认，请稍后查询</p>
          <p class="cashier-help">{{ error }}</p>
          <button type="button" class="cashier-pay" :disabled="busy" @click="$emit('retry')">重新查询</button>
        </template>
        <template v-else>
          <span class="cashier-spinner" aria-hidden="true"></span>
          <p class="progress-title">{{ waitingLong ? '当前请求较多，订单结果确认中' : '正在为你创建订单…' }}</p>
          <p class="cashier-help">确认成功后，即可在此完成付款</p>
        </template>
        <p class="cashier-help cashier-footer">关闭后可在原商品处查看抢购结果</p>
      </div>
    </section>
  </div>
</template>
<style scoped>
.seckill-cashier-mask { position: fixed; inset: 0; z-index: 120; background: #12251b99; backdrop-filter: blur(5px); display: grid; place-items: center; padding: 16px; }
.seckill-cashier { box-sizing: border-box; width: min(100%, 440px); max-height: 90dvh; overflow-y: auto; border-radius: 24px; padding: 26px; background: #fff; color: #193c2c; box-shadow: 0 24px 80px #061c2440; }
header { display: flex; align-items: start; justify-content: space-between; gap: 12px; }
h2 { font-size: 21px; margin: 7px 0 24px; } h3 { font-size: 18px; margin: 16px 0 0; } p { line-height: 1.6; }
.cashier-eyebrow { font-size: 11px; letter-spacing: 1px; color: #71877b; }
button { cursor: pointer; font: inherit; } button:disabled { cursor: wait; opacity: .55; } button:focus-visible, summary:focus-visible { outline: 3px solid #66aa80; outline-offset: 3px; }
.cashier-close { border: 0; border-radius: 50%; background: #f0f5f2; color: #52695a; font-size: 25px; width: 36px; height: 36px; }
.cashier-cover { display: block; width: 72px; height: 72px; border-radius: 16px; margin: 14px auto 0; }
.cashier-progress { text-align: center; padding: 24px 0 4px; min-height: 120px; }
.progress-title { font-size: 15px; font-weight: 600; margin: 12px 0 6px; }
.cashier-spinner { display: inline-block; width: 26px; height: 26px; border: 3px solid #e1ece5; border-top-color: #246443; border-radius: 50%; animation: cashier-spin 1s linear infinite; }
@keyframes cashier-spin { to { transform: rotate(360deg); } }
@media (prefers-reduced-motion: reduce) { .cashier-spinner { animation: none; } }
.cashier-summary { text-align: center; border-radius: 18px; padding: 24px 12px; background: linear-gradient(145deg, #f0f7f2, #f9fbf5); }
.cashier-status { display: inline-block; font-size: 12px; background: #fff; border: 1px solid #dae7de; border-radius: 20px; padding: 4px 12px; color: #657b5f; }
small { color: #64766b; font-size: 12px; }
.cashier-amount { font-size: 42px; letter-spacing: -1.5px; line-height: 1.2; font-weight: 750; margin: 16px 0 10px; font-variant-numeric: tabular-nums; }
.cashier-amount span { font-size: 23px; margin-right: 4px; }
.cashier-countdown { text-align: center; font-size: 13px; color: #718071; margin: 18px 0; } .cashier-countdown strong { font-variant-numeric: tabular-nums; color: #386448; margin-left: 6px; }
.cashier-pay { width: 100%; border: none; border-radius: 12px; background: #246443; color: white; padding: 15px; font-weight: 650; box-shadow: 0 5px 14px #24644320; margin-top: 8px; }
.cashier-details { border-top: 1px solid #e7ede8; border-bottom: 1px solid #e7ede8; margin-top: 22px; padding: 15px 0; }
summary { cursor: pointer; font-size: 13px; color: #65776a; }
dl { display: grid; grid-template-columns: 75px minmax(0, 1fr); gap: 10px; font-size: 12px; margin: 18px 0; }
dt { color: #64766b; } dd { margin: 0; overflow-wrap: anywhere; }
.cashier-recovery { display: flex; flex-wrap: wrap; gap: 8px; }
.cashier-recovery button, .cashier-error button, .cashier-cancel button { border: none; background: #f1f5f2; color: #426451; border-radius: 8px; padding: 9px 12px; font-size: 12px; min-height: 36px; }
.cashier-cancel { text-align: center; margin-top: 14px; font-size: 13px; } .cashier-cancel button { background: transparent; margin: 0 4px; } .cashier-cancel .cashier-danger { background: #fff0ed; color: #a73427; }
.cashier-help { font-size: 11px; color: #7b897e; margin-bottom: 0; } .cashier-footer { text-align: center; }
.cashier-error { color: #a92d21; padding: 12px; border-radius: 10px; background: #fff2ef; font-size: 13px; } .cashier-error button { margin-left: 8px; }
.cashier-warning { color: #996800; } .cashier-notice, .cashier-delivery { font-size: 13px; }
@media (max-width: 480px) { .seckill-cashier { padding: 20px; border-radius: 20px; } }
</style>
