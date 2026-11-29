package com.hm.badminton.seckill.v2.model;

import lombok.Data;
import lombok.EqualsAndHashCode;
import java.time.LocalDateTime;
import java.math.BigDecimal;
import com.hm.badminton.seckill.v2.model.V2States.*;

/** Typed persistence snapshot; services validate commands and SQL guards enforce transitions. */
@Data
@EqualsAndHashCode(callSuper = true)
public class MockRefundRow extends V2AuditRow {
    private String refundNo;
    private String merchantPaymentNo;
    private BigDecimal amount;
    private MockRefundState status;
    private LocalDateTime refundedAt;
}
