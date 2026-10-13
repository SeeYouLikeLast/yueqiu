package com.hm.badminton.seckill.v2.mapper;

import com.hm.badminton.seckill.v2.model.QualificationRow;
import org.apache.ibatis.annotations.*;
import java.time.LocalDateTime;

public interface SeckillQualificationMapper {
    @Insert("""
        insert into seckill_qualification_v2(type,activity_id,user_id,status,created_at,updated_at)
        values(#{type},#{activityId},#{userId},'FREE',#{now},#{now}) on duplicate key update user_id=user_id
        """)
    int insertFreeIfAbsent(@Param("type") int type,@Param("activityId") long activityId,
                           @Param("userId") long userId,@Param("now") LocalDateTime now);

    @Select("""
        select * from seckill_qualification_v2 where type=#{type} and activity_id=#{activityId} and user_id=#{userId} for update
        """)
    QualificationRow selectForUpdate(@Param("type") int type,@Param("activityId") long activityId,@Param("userId") long userId);

    @Update("""
        update seckill_qualification_v2 set status='HELD',owner_request_id=#{requestId},order_id=#{orderId},
        version=version+1,updated_at=#{now}
        where type=#{type} and activity_id=#{activityId} and user_id=#{userId}
        and status='FREE' and owner_request_id is null and order_id is null
        """)
    int occupyIfFree(@Param("type") int type,@Param("activityId") long activityId,@Param("userId") long userId,
                     @Param("requestId") String requestId,@Param("orderId") long orderId,@Param("now") LocalDateTime now);

    @Update("""
        update seckill_qualification_v2 set status='PURCHASED',version=version+1,updated_at=#{now}
        where type=#{type} and activity_id=#{activityId} and user_id=#{userId}
        and status='HELD' and owner_request_id=#{requestId} and order_id=#{orderId}
        """)
    int purchaseIfOwner(@Param("type") int type,@Param("activityId") long activityId,@Param("userId") long userId,
                        @Param("requestId") String requestId,@Param("orderId") long orderId,@Param("now") LocalDateTime now);

    @Update("""
        update seckill_qualification_v2 set status='FREE',owner_request_id=null,order_id=null,version=version+1,updated_at=#{now}
        where type=#{type} and activity_id=#{activityId} and user_id=#{userId}
        and status='HELD' and owner_request_id=#{requestId}
        """)
    int releaseIfOwner(@Param("type") int type,@Param("activityId") long activityId,@Param("userId") long userId,
                       @Param("requestId") String requestId,@Param("now") LocalDateTime now);
}
