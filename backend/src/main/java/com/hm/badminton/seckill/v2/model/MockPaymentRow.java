package com.hm.badminton.seckill.v2.model;

import lombok.Data;
import lombok.EqualsAndHashCode;
import java.time.LocalDateTime;
import java.math.BigDecimal;
import com.hm.badminton.seckill.v2.model.V2States.*;

/** Typed persistence snapshot; services validate commands and SQL guards enforce transitions. */
@Data
@EqualsAndHashCode(callSuper = true)
public class MockPaymentRow extends V2AuditRow {
    private String merchantPaymentNo;
    private Long orderId;
    private Long userId;
    private BigDecimal amount;
    private String currency;
    private LocalDateTime expireAt;
    private String providerTradeNo;
    private ProviderState status;
    private LocalDateTime paidAt;
    private LocalDateTime closedAt;
    private String callbackEventId;
    private NotifyState notifyState;
    private Integer notifyAttempts;
    private LocalDateTime nextNotifyAt;
    private String leaseToken;
    private LocalDateTime leaseUntil;
}
