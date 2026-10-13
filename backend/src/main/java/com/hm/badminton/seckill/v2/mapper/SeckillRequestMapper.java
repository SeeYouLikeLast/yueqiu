package com.hm.badminton.seckill.v2.mapper;

import com.hm.badminton.seckill.v2.model.RequestRow;
import com.hm.badminton.seckill.v2.model.V2States.*;
import org.apache.ibatis.annotations.*;
import java.time.LocalDateTime;
import java.util.List;

public interface SeckillRequestMapper {
    @Insert("""
        insert into seckill_request_v2
        (request_id,user_id,activity_id,type,order_id,payload_hash,status,reason_code,admitted_at,admission_expire_at,redis_epoch,created_at,updated_at)
        values(#{requestId},#{userId},#{activityId},#{type},#{orderId},#{payloadHash},#{status},#{reasonCode},#{admittedAt},#{admissionExpireAt},#{redisEpoch},#{createdAt},#{updatedAt})
        on duplicate key update request_id=request_id
        """)
    int insertDecisionIfAbsent(RequestRow row);

    @Select("select * from seckill_request_v2 where request_id=#{requestId} for update")
    RequestRow selectForUpdate(String requestId);

    @Select("select * from seckill_request_v2 where request_id=#{requestId}")
    RequestRow select(String requestId);

    @Update("""
        update seckill_request_v2 set order_id=#{orderId},status='ORDER_CREATED',updated_at=#{now}
        where request_id=#{requestId} and status='RECEIVED' and order_id is null
        """)
    int markOrderCreated(@Param("requestId") String requestId, @Param("orderId") long orderId, @Param("now") LocalDateTime now);

    @Update("""
        update seckill_request_v2 set status=#{target},reason_code=#{reason},updated_at=#{now}
        where request_id=#{requestId} and status=#{expected} and status in ('RECEIVED','ORDER_CREATED')
        and #{target} in ('FAILED','CLOSED')
        """)
    int markTerminal(@Param("requestId") String requestId, @Param("expected") RequestState expected,
                     @Param("target") RequestState target, @Param("reason") String reason, @Param("now") LocalDateTime now);

    @Update("""
        update seckill_request_v2 set redis_action=#{action},redis_sync_state='PENDING',
        redis_next_retry_at=#{now},updated_at=#{now}
        where request_id=#{requestId} and redis_epoch=#{epoch} and redis_action in ('NONE',#{action})
        and #{action} in ('CONFIRM','RELEASE')
        """)
    int scheduleRedisSync(@Param("requestId") String requestId, @Param("epoch") long epoch,
                          @Param("action") RedisAction action, @Param("now") LocalDateTime now);

    @Select("""
        select * from seckill_request_v2 where redis_sync_state='PENDING'
        and (redis_next_retry_at is null or redis_next_retry_at<=#{now})
        and (redis_lease_until is null or redis_lease_until<=#{now})
        order by redis_next_retry_at,request_id limit #{limit}
        """)
    List<RequestRow> listRedisSyncDue(@Param("now") LocalDateTime now, @Param("limit") int limit);

    @Update("""
        update seckill_request_v2 set redis_lease_token=#{token},redis_lease_until=#{until},updated_at=#{now}
        where request_id=#{requestId} and redis_sync_state='PENDING'
        and (redis_next_retry_at is null or redis_next_retry_at<=#{now})
        and (redis_lease_until is null or redis_lease_until<=#{now}) and #{until}>#{now}
        """)
    int claimRedisSync(@Param("requestId") String requestId,@Param("token") String token,
                       @Param("until") LocalDateTime until,@Param("now") LocalDateTime now);

    @Update("""
        update seckill_request_v2 set redis_sync_state='DONE',redis_lease_token=null,redis_lease_until=null,updated_at=#{now}
        where request_id=#{requestId} and redis_epoch=#{epoch} and redis_sync_state='PENDING'
        and redis_lease_token=#{token} and redis_lease_until>#{now}
        """)
    int completeRedisSync(@Param("requestId") String requestId,@Param("epoch") long epoch,
                          @Param("token") String token,@Param("now") LocalDateTime now);

    @Update("""
        update seckill_request_v2 set redis_retry_count=redis_retry_count+1,redis_next_retry_at=#{next},
        redis_lease_token=null,redis_lease_until=null,last_error_code=#{error},updated_at=#{now}
        where request_id=#{requestId} and redis_sync_state='PENDING' and redis_lease_token=#{token}
        """)
    int deferRedisSync(@Param("requestId") String requestId,@Param("token") String token,
                       @Param("next") LocalDateTime next,@Param("error") String error,@Param("now") LocalDateTime now);
}
