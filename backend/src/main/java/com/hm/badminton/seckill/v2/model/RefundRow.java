package com.hm.badminton.seckill.v2.model;

import lombok.Data;
import lombok.EqualsAndHashCode;
import java.time.LocalDateTime;
import java.math.BigDecimal;
import com.hm.badminton.seckill.v2.model.V2States.*;

/** Typed persistence snapshot; services validate commands and SQL guards enforce transitions. */
@Data
@EqualsAndHashCode(callSuper = true)
public class RefundRow extends V2AuditRow {
    private Long id;
    private String refundNo;
    private Long orderId;
    private String merchantPaymentNo;
    private String providerTradeNo;
    private BigDecimal amount;
    private String reason;
    private RefundState status;
    private Integer attempts;
    private LocalDateTime nextRetryAt;
    private String leaseToken;
    private LocalDateTime leaseUntil;
    private String lastErrorCode;
    private LocalDateTime refundedAt;
}
