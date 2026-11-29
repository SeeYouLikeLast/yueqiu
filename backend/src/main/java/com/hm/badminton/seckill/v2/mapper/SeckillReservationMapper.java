package com.hm.badminton.seckill.v2.mapper;

import com.hm.badminton.seckill.v2.model.ReservationRow;
import org.apache.ibatis.annotations.*;
import java.time.LocalDateTime;

/** Caller must include reservation CAS and stock movement in the same lifecycle transaction. */
public interface SeckillReservationMapper {
    @Insert("""
        insert into seckill_reservation_v2(order_id,request_id,type,activity_id,quantity,state,created_at,updated_at)
        values(#{orderId},#{requestId},#{type},#{activityId},1,'HELD',#{now},#{now})
        """)
    int insertHeld(@Param("orderId") long orderId,@Param("requestId") String requestId,@Param("type") int type,
                   @Param("activityId") long activityId,@Param("now") LocalDateTime now);

    @Select("select * from seckill_reservation_v2 where order_id=#{orderId} for update")
    ReservationRow selectForUpdate(long orderId);

    @Update("""
        update seckill_reservation_v2 set state='CONFIRMED',confirmed_at=#{now},updated_at=#{now}
        where order_id=#{orderId} and state='HELD'
        """)
    int confirmIfHeld(@Param("orderId") long orderId,@Param("now") LocalDateTime now);

    @Update("""
        update seckill_reservation_v2 set state='RELEASED',released_at=#{now},updated_at=#{now}
        where order_id=#{orderId} and state='HELD'
        """)
    int releaseIfHeld(@Param("orderId") long orderId,@Param("now") LocalDateTime now);
}
