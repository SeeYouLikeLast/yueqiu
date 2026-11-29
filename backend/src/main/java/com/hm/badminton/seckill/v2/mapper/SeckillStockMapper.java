package com.hm.badminton.seckill.v2.mapper;

import com.hm.badminton.seckill.v2.model.StockRow;
import org.apache.ibatis.annotations.*;
import java.time.LocalDateTime;
import java.util.List;

public interface SeckillStockMapper {
    @Select("select * from seckill_stock_v2 where (type>#{afterType} or (type=#{afterType} and activity_id>#{afterActivity})) order by type,activity_id limit #{limit}")
    List<StockRow> listScanAfter(@Param("afterType") int afterType,@Param("afterActivity") long afterActivity,@Param("limit") int limit);
    @Select("select * from seckill_stock_v2 where type=#{type} and activity_id=#{activityId} for update")
    StockRow selectForUpdate(@Param("type") int type, @Param("activityId") long activityId);

    @Select("select * from seckill_stock_v2 where type=#{type} and activity_id=#{activityId}")
    StockRow select(@Param("type") int type, @Param("activityId") long activityId);

    @Update("""
        update seckill_stock_v2 set total_stock=total_stock+#{quantity}, available_stock=available_stock+#{quantity},
        version=version+1, updated_at=#{now}
        where type=#{type} and activity_id=#{activityId} and status='PREPARING'
        and #{quantity}>0 and total_stock<=2147483647-#{quantity}
        """)
    int allocate(@Param("type") int type, @Param("activityId") long activityId,
                 @Param("quantity") int quantity, @Param("now") LocalDateTime now);

    @Update("""
        update seckill_stock_v2 set available_stock=available_stock-1, locked_stock=locked_stock+1,
        version=version+1, updated_at=#{now}
        where type=#{type} and activity_id=#{activityId} and available_stock>0 and status='OPEN'
        """)
    int reserveIfAvailable(@Param("type") int type, @Param("activityId") long activityId, @Param("now") LocalDateTime now);

    @Update("""
        update seckill_stock_v2 set locked_stock=locked_stock-1, sold_stock=sold_stock+1,
        version=version+1, updated_at=#{now}
        where type=#{type} and activity_id=#{activityId} and locked_stock>0
        """)
    int confirmIfHeld(@Param("type") int type, @Param("activityId") long activityId, @Param("now") LocalDateTime now);

    @Update("""
        update seckill_stock_v2 set locked_stock=locked_stock-1, available_stock=available_stock+1,
        version=version+1, updated_at=#{now}
        where type=#{type} and activity_id=#{activityId} and locked_stock>0
        """)
    int releaseIfHeld(@Param("type") int type, @Param("activityId") long activityId, @Param("now") LocalDateTime now);

    @Update("""
        update seckill_stock_v2 set total_stock=total_stock-#{quantity}, available_stock=available_stock-#{quantity},
        version=version+1, updated_at=#{now}
        where type=#{type} and activity_id=#{activityId} and status in ('PAUSED','ENDED')
        and #{quantity}>0 and available_stock>=#{quantity}
        """)
    int returnAvailable(@Param("type") int type, @Param("activityId") long activityId,
                        @Param("quantity") int quantity, @Param("now") LocalDateTime now);
}
