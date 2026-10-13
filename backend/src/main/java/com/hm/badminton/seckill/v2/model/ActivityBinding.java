package com.hm.badminton.seckill.v2.model;

import lombok.Data;
import java.time.LocalDateTime;

@Data
public class ActivityBinding {
    private Long activityId;
    private Long productId;
    private Long inventoryId;
    private Integer flowVersion;
    private Integer status;
    private LocalDateTime startAt;
    private LocalDateTime endAt;
}
