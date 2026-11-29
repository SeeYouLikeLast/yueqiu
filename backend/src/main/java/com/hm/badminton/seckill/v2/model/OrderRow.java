package com.hm.badminton.seckill.v2.model;

import lombok.Data;
import lombok.EqualsAndHashCode;
import java.time.LocalDateTime;
import java.math.BigDecimal;
import com.hm.badminton.seckill.v2.model.V2States.*;

/** Typed persistence snapshot; services validate commands and SQL guards enforce transitions. */
@Data
@EqualsAndHashCode(callSuper = true)
public class OrderRow extends V2AuditRow {
    private Long id;
    private String requestId;
    private String orderNo;
    private Integer type;
    private Long activityId;
    private Long userId;
    private Long productId;
    private Long inventoryId;
    private String productSnapshot;
    private Integer quantity;
    private BigDecimal amount;
    private String currency;
    private OrderState status;
    private LocalDateTime payExpireAt;
    private LocalDateTime closeCheckAt;
    private String timeoutEventId;
    private TimeoutPublishState timeoutPublishState;
    private Integer timeoutPublishAttempts;
    private LocalDateTime timeoutNextPublishAt;
    private String timeoutLeaseToken;
    private LocalDateTime timeoutLeaseUntil;
    private LocalDateTime closeNextRetryAt;
    private String closeLeaseToken;
    private LocalDateTime closeLeaseUntil;
    private LocalDateTime paidAt;
    private LocalDateTime closedAt;
    private String closeReason;
    private Long version;
}
