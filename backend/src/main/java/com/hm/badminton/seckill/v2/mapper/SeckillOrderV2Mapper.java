package com.hm.badminton.seckill.v2.mapper;

import com.hm.badminton.seckill.v2.model.OrderRow;
import org.apache.ibatis.annotations.*;
import java.time.LocalDateTime;
import java.util.List;

public interface SeckillOrderV2Mapper {
    @Insert("""
        insert into seckill_order_v2(id,request_id,order_no,type,activity_id,user_id,product_id,inventory_id,product_snapshot,
        quantity,amount,currency,status,pay_expire_at,close_check_at,timeout_event_id,created_at,updated_at)
        values(#{id},#{requestId},#{orderNo},#{type},#{activityId},#{userId},#{productId},#{inventoryId},#{productSnapshot},
        #{quantity},#{amount},#{currency},#{status},#{payExpireAt},#{closeCheckAt},#{timeoutEventId},#{createdAt},#{updatedAt})
        """)
    int insert(OrderRow row);

    @Select("select * from seckill_order_v2 where request_id=#{requestId}")
    OrderRow selectByRequestId(String requestId);

    @Select("select * from seckill_order_v2 where id=#{id}")
    OrderRow selectById(long id);

    @Select("select count(*) from seckill_order_v2 where user_id=#{userId} and type=#{type}")
    long countByUser(@Param("userId") long userId,@Param("type") int type);

    @Select("select * from seckill_order_v2 where id=#{id} for update")
    OrderRow selectForUpdate(long id);

    @Select("""
        select * from seckill_order_v2 where user_id=#{userId} and type=#{type}
        order by created_at desc,id desc limit #{limit} offset #{offset}
        """)
    List<OrderRow> listByUser(@Param("userId") long userId,@Param("type") int type,@Param("limit") int limit,@Param("offset") int offset);

    @Update("""
        update seckill_order_v2 set status='PAID',paid_at=#{paidAt},timeout_publish_state='DONE',version=version+1,updated_at=#{now}
        where id=#{id} and version=#{version} and status in ('WAIT_PAY','CLOSING')
        """)
    int markPaidIfPayable(@Param("id") long id,@Param("version") long version,
                          @Param("paidAt") LocalDateTime paidAt,@Param("now") LocalDateTime now);

    @Update("""
        update seckill_order_v2 set status='CLOSING',close_reason=#{reason},close_next_retry_at=#{now},
        version=version+1,updated_at=#{now} where id=#{id} and version=#{version} and status='WAIT_PAY'
        """)
    int markClosingIfWaiting(@Param("id") long id,@Param("version") long version,@Param("reason") String reason,@Param("now") LocalDateTime now);

    @Update("""
        update seckill_order_v2 set status='CLOSED',closed_at=#{now},close_reason=#{reason},timeout_publish_state='DONE',
        version=version+1,updated_at=#{now} where id=#{id} and version=#{version} and status='CLOSING'
        """)
    int markClosedIfClosing(@Param("id") long id,@Param("version") long version,@Param("reason") String reason,@Param("now") LocalDateTime now);

    @Select("""
        select * from seckill_order_v2 where (status='CLOSING' or (status='WAIT_PAY' and close_check_at<=#{now}))
        and (close_next_retry_at is null or close_next_retry_at<=#{now})
        and (close_lease_until is null or close_lease_until<=#{now}) order by close_check_at,id limit #{limit}
        """)
    List<OrderRow> listCloseDue(@Param("now") LocalDateTime now,@Param("limit") int limit);

    @Select("""
        select * from seckill_order_v2 where timeout_publish_state in ('PENDING','INFLIGHT')
        and status in ('WAIT_PAY','CLOSING') and (timeout_next_publish_at is null or timeout_next_publish_at<=#{now})
        and (timeout_lease_until is null or timeout_lease_until<=#{now}) order by timeout_next_publish_at,id limit #{limit}
        """)
    List<OrderRow> listTimeoutPublishDue(@Param("now") LocalDateTime now,@Param("limit") int limit);

    @Update("""
        update seckill_order_v2 set timeout_publish_state='INFLIGHT',timeout_lease_token=#{token},
        timeout_lease_until=#{until},timeout_publish_attempts=timeout_publish_attempts+1,updated_at=#{now}
        where id=#{id} and status in ('WAIT_PAY','CLOSING') and timeout_publish_state in ('PENDING','INFLIGHT')
        and (timeout_next_publish_at is null or timeout_next_publish_at<=#{now})
        and (timeout_lease_until is null or timeout_lease_until<=#{now}) and #{until}>#{now}
        """)
    int claimTimeout(@Param("id") long id,@Param("token") String token,@Param("until") LocalDateTime until,@Param("now") LocalDateTime now);

    @Update("""
        update seckill_order_v2 set timeout_publish_state='PUBLISHED',timeout_lease_token=null,timeout_lease_until=null,updated_at=#{now}
        where id=#{id} and timeout_publish_state='INFLIGHT' and timeout_lease_token=#{token}
        and timeout_lease_until>#{now}
        """)
    int completeTimeoutPublish(@Param("id") long id,@Param("token") String token,@Param("now") LocalDateTime now);
}
