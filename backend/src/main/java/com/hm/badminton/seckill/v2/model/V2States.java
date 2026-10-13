package com.hm.badminton.seckill.v2.model;

/** Persisted domain states. Publishing ACK and actual mail delivery are separate. */
public final class V2States {
    private V2States() {}
    public enum RequestState { RECEIVED, ORDER_CREATED, FAILED, CLOSED }
    public enum ActivityState { PREPARING, OPEN, PAUSED, ENDED }
    public enum QuotaAction { ALLOCATE, RETURN }
    public enum RedisAction { NONE, CONFIRM, RELEASE }
    public enum RedisSyncState { NONE, PENDING, DONE, MANUAL }
    public enum QualificationState { FREE, HELD, PURCHASED }
    public enum OrderState {
        WAIT_PAY, CLOSING, PAID, CLOSED;
        public boolean canTransitionTo(OrderState target) {
            return this == WAIT_PAY && (target == PAID || target == CLOSING) ||
                    this == CLOSING && (target == PAID || target == CLOSED);
        }
    }
    public enum ReservationState {
        HELD, CONFIRMED, RELEASED;
        public boolean canTransitionTo(ReservationState target) {
            return this == HELD && (target == CONFIRMED || target == RELEASED);
        }
    }
    public enum PaymentState { CREATING, WAITING, SUCCESS, CLOSED }
    public enum ProviderState {
        CREATED, SUCCESS, CLOSED;
        public boolean canTransitionTo(ProviderState target) {
            return this == CREATED && (target == SUCCESS || target == CLOSED);
        }
    }
    public enum TimeoutPublishState { PENDING, INFLIGHT, PUBLISHED, DONE }
    public enum PublishState { PENDING, INFLIGHT, PUBLISHED }
    public enum NotifyState { NONE, PENDING, INFLIGHT, ACKED, MANUAL }
    public enum DeliveryState {
        WAITING, SENDING, RETRY, SENT, UNKNOWN, SKIPPED, FAILED;
        public boolean canTransitionTo(DeliveryState target) {
            return (this == WAITING || this == RETRY) && target == SENDING ||
                    this == SENDING && (target == SENT || target == RETRY || target == UNKNOWN || target == FAILED) ||
                    this == WAITING && target == SKIPPED;
        }
    }
    public enum RefundState { PENDING, PROCESSING, SUCCESS, FAILED }
    public enum MockRefundState { SUCCESS, FAILED }
    public enum RecoveryKind { CREATE, TIMEOUT, MAIL, PAYMENT, REFUND, REDIS }
    public enum RecoveryState { PENDING, RUNNING, DONE, MANUAL }
}
