package com.hm.badminton.seckill.v2.model;

import lombok.Data;
import lombok.EqualsAndHashCode;
import java.time.LocalDateTime;
import java.math.BigDecimal;
import com.hm.badminton.seckill.v2.model.V2States.*;

/** Typed persistence snapshot; services validate commands and SQL guards enforce transitions. */
@Data
@EqualsAndHashCode(callSuper = true)
public class RecoveryTaskRow extends V2AuditRow {
    private Long id;
    private String taskKey;
    private RecoveryKind kind;
    private String bizId;
    private String sourceMessageId;
    private String payload;
    private RecoveryState status;
    private Integer attempts;
    private LocalDateTime nextRunAt;
    private String leaseToken;
    private LocalDateTime leaseUntil;
    private String lastErrorCode;
    private String auditNote;
}
