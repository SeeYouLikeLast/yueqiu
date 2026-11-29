package com.hm.badminton.seckill.v2.model;

import lombok.Data;
import lombok.EqualsAndHashCode;
import java.time.LocalDateTime;
import java.math.BigDecimal;
import com.hm.badminton.seckill.v2.model.V2States.*;

/** Typed persistence snapshot; services validate commands and SQL guards enforce transitions. */
@Data
@EqualsAndHashCode(callSuper = true)
public class PaymentRow extends V2AuditRow {
    private Long id;
    private Long orderId;
    private String merchantPaymentNo;
    private String providerTradeNo;
    private BigDecimal amount;
    private String currency;
    private PaymentState status;
    private LocalDateTime expireAt;
    private LocalDateTime paidAt;
    private String lastCallbackEventId;
    private LocalDateTime reconcileNextAt;
    private Integer reconcileAttempts;
    private String leaseToken;
    private LocalDateTime leaseUntil;
}
