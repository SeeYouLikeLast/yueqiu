package com.hm.badminton.seckill.v2.model;

import lombok.Data;
import lombok.EqualsAndHashCode;
import java.time.LocalDateTime;
import java.math.BigDecimal;
import com.hm.badminton.seckill.v2.model.V2States.*;

/** Typed persistence snapshot; services validate commands and SQL guards enforce transitions. */
@Data
@EqualsAndHashCode(callSuper = true)
public class QuotaLogRow extends V2AuditRow {
    private Long id;
    private String operationId;
    private Integer type;
    private Long activityId;
    private Long productId;
    private Long inventoryId;
    private QuotaAction action;
    private Integer quantity;
}
