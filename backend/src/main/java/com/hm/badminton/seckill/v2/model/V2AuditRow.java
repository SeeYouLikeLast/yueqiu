package com.hm.badminton.seckill.v2.model;

import lombok.Data;
import java.time.LocalDateTime;

@Data
public abstract class V2AuditRow {
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
