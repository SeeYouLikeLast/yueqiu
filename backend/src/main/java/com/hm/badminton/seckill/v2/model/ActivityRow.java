package com.hm.badminton.seckill.v2.model;
import lombok.Data;
import java.math.BigDecimal;
import java.time.*;
@Data
public class ActivityRow {
    private Long activityId,productId,inventoryId;
    private Integer type,flowVersion,status;
    private String productName,coverUrl,sportCode;
    private BigDecimal seckillPrice;
    private LocalDateTime startAt,endAt;
    private LocalDate serviceDate;
    private LocalTime startTime,endTime;
}
