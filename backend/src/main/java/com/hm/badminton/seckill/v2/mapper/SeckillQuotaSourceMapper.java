package com.hm.badminton.seckill.v2.mapper;

import com.hm.badminton.seckill.v2.model.ActivityBinding;
import org.apache.ibatis.annotations.*;
import java.time.*;

public interface SeckillQuotaSourceMapper {
    @Select("""
        <script><choose><when test="type == 2">
        select id activity_id,equipment_id product_id,null inventory_id,flow_version,status,start_at,end_at
        from seckill_equipment where id=#{activityId} for update
        </when><otherwise>
        select id activity_id,venue_id product_id,inventory_id,flow_version,status,start_at,end_at
        from seckill_venue where id=#{activityId} for update
        </otherwise></choose></script>
        """)
    ActivityBinding selectActivityForUpdate(@Param("type") int type, @Param("activityId") long activityId);

    @Select("""
        <script><choose><when test="type == 2">
        select count(*) from order_seckill_equipment where seckill_id=#{activityId}
        </when><otherwise>
        select count(*) from order_seckill_venue where seckill_id=#{activityId}
        </otherwise></choose></script>
        """)
    int countLegacyOrders(@Param("type") int type, @Param("activityId") long activityId);

    @Update("""
        update equipment set stock=stock-#{quantity}
        where id=#{productId} and status=1 and stock>=#{quantity} and #{quantity}>0
        """)
    int deductEquipment(@Param("productId") long productId, @Param("quantity") int quantity);

    @Update("""
        update venue_inventory set available_stock=available_stock-#{quantity},
        total_stock=total_stock-#{quantity}, updated_at=#{legacyNow}
        where id=#{inventoryId} and product_id=#{productId} and venue_id is not null
        and status='可售' and #{quantity}>0 and available_stock>=#{quantity} and total_stock>=#{quantity}
        and cast(total_stock as decimal(20,0))=cast(available_stock as decimal(20,0))+locked_stock+sold_stock
        and (service_date>#{serviceDate} or (service_date=#{serviceDate} and start_time>#{serviceTime}))
        and exists(select 1 from venue p where p.id=#{productId} and p.venue_id is not null and p.status=1)
        """)
    int deductVenue(@Param("productId") long productId, @Param("inventoryId") long inventoryId,
                    @Param("quantity") int quantity, @Param("serviceDate") LocalDate serviceDate,
                    @Param("serviceTime") LocalTime serviceTime, @Param("legacyNow") LocalDateTime legacyNow);
}
