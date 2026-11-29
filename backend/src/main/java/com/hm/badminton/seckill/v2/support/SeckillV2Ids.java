package com.hm.badminton.seckill.v2.support;

/** Stable business keys shared by creation, close, callback and recovery. */
public final class SeckillV2Ids {
    private SeckillV2Ids() {}
    private static String decimal(long id) {
        if (id <= 0) throw new IllegalArgumentException("id must be positive");
        return Long.toString(id);
    }
    public static String orderNo(long orderId) { return "SK" + decimal(orderId); }
    public static String paymentNo(long orderId) { return "SKPAY" + decimal(orderId); }
    public static String timeoutEvent(long orderId) { return "timeout:" + decimal(orderId); }
    public static String paidMailEvent(long orderId) { return "paid-mail:" + decimal(orderId) + ":v1"; }
}
