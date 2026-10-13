package com.hm.badminton.seckill.v2.mapper;
import com.hm.badminton.seckill.v2.model.ActivityRow;
import org.apache.ibatis.annotations.*;
import java.util.List;
public interface SeckillActivityV2Mapper {
    @Select("""
    <script><choose><when test="type==2">
    select a.id activity_id,2 type,a.equipment_id product_id,null inventory_id,a.flow_version,a.status,
      a.start_at,a.end_at,a.seckill_price,p.name product_name,p.cover_url
    from seckill_equipment a join equipment p on p.id=a.equipment_id
    </when><otherwise>
    select a.id activity_id,1 type,a.venue_id product_id,a.inventory_id,a.flow_version,a.status,
      a.start_at,a.end_at,a.seckill_price,p.title product_name,p.cover_url,
      i.service_date,i.start_time,i.end_time
    from seckill_venue a join venue p on p.id=a.venue_id join venue_inventory i on i.id=a.inventory_id
    </otherwise></choose>
    where a.id=#{activityId} and a.flow_version=2
    </script>
    """)
    ActivityRow select(@Param("type") int type,@Param("activityId") long activityId);
    @Select("""
    <script><choose><when test="type==2">
    select a.id activity_id,2 type,a.equipment_id product_id,null inventory_id,a.flow_version,a.status,
      a.start_at,a.end_at,a.seckill_price,p.name product_name,p.cover_url,p.sport_code
    from seckill_equipment a join equipment p on p.id=a.equipment_id
    where a.flow_version=2 and a.status=1
    <if test="categoryId!=null">and p.category_id=#{categoryId}</if>
    </when><otherwise>
    select a.id activity_id,1 type,a.venue_id product_id,a.inventory_id,a.flow_version,a.status,
      a.start_at,a.end_at,a.seckill_price,p.title product_name,p.cover_url,p.sport_code,
      i.service_date,i.start_time,i.end_time
    from seckill_venue a join venue p on p.id=a.venue_id join venue_inventory i on i.id=a.inventory_id
    where a.flow_version=2 and a.status=1 and p.status=1
    </otherwise></choose>
    <if test="sport!=null and sport!=''">and p.sport_code=#{sport}</if>
    order by a.start_at desc,a.id limit #{limit}
    </script>
    """)
    List<ActivityRow> list(@Param("type") int type,@Param("sport") String sport,@Param("categoryId") Long categoryId,@Param("limit") int limit);
}
