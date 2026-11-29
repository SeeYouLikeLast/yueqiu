package com.hm.badminton.seckill.v2.mapper;

import com.hm.badminton.seckill.v2.model.QuotaLogRow;
import org.apache.ibatis.annotations.*;

public interface SeckillQuotaLogMapper {
    @Select("select * from seckill_quota_log_v2 where operation_id=#{operationId}")
    QuotaLogRow selectByOperationId(String operationId);

    @Select("select * from seckill_quota_log_v2 where operation_id=#{operationId} for update")
    QuotaLogRow selectByOperationIdForUpdate(String operationId);

    @Insert("""
        insert into seckill_quota_log_v2
        (id,operation_id,type,activity_id,product_id,inventory_id,action,quantity,created_at,updated_at)
        values(#{id},#{operationId},#{type},#{activityId},#{productId},#{inventoryId},#{action},#{quantity},#{createdAt},#{updatedAt})
        """)
    int insertByOperationId(QuotaLogRow log);
}
