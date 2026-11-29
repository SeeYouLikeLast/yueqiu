package com.hm.badminton.seckill.v2.model;

import lombok.Data;
import lombok.EqualsAndHashCode;
import java.time.LocalDateTime;
import java.math.BigDecimal;
import com.hm.badminton.seckill.v2.model.V2States.*;

/** Typed persistence snapshot; services validate commands and SQL guards enforce transitions. */
@Data
@EqualsAndHashCode(callSuper = true)
public class RequestRow extends V2AuditRow {
    private String requestId;
    private Long userId;
    private Long activityId;
    private Integer type;
    private Long orderId;
    private String payloadHash;
    private RequestState status;
    private LocalDateTime admittedAt;
    private LocalDateTime admissionExpireAt;
    private String reasonCode;
    private Long redisEpoch;
    private RedisAction redisAction;
    private RedisSyncState redisSyncState;
    private Integer redisRetryCount;
    private LocalDateTime redisNextRetryAt;
    private String redisLeaseToken;
    private LocalDateTime redisLeaseUntil;
    private String lastErrorCode;
}
