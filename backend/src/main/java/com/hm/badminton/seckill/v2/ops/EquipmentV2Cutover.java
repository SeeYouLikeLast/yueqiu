package com.hm.badminton.seckill.v2.ops;

import com.hm.badminton.seckill.v2.service.SeckillV2InventoryService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.sql.Statement;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

/** 一次性、内部发布工具：只重开经确认的六个装备活动，不修改场所及历史订单。不是 Spring Bean。 */
public final class EquipmentV2Cutover {
    private static final int[] PRODUCTS={1,4,7,10,13,16}, QUOTAS={17,20,23,25,29,32}, PRICES={64,49,56,71,114,64};
    private static final ZoneId CHINA=ZoneId.of("Asia/Shanghai");
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final SeckillV2InventoryService inventory;
    private final Clock clock;
    public EquipmentV2Cutover(JdbcTemplate db,PlatformTransactionManager manager,SeckillV2InventoryService inventory,Clock clock) {
        this.db=db;this.tx=new TransactionTemplate(manager);this.inventory=inventory;this.clock=clock;
    }
    public record Window(Instant start,Instant end) {}
    @FunctionalInterface public interface PrepareGate {
        void prepare(long activity,long product,int quota,String price,long start,long end);
    }
    private String operation(int i){return "equipment-relaunch-20261102-"+(i+1);}
    private static void require(boolean condition,String reason){if(!condition)throw new IllegalStateException(reason);}
    private List<Long> mapping() {
        List<Long> result=new ArrayList<>();
        for(int i=0;i<6;i++) {
            var rows=db.queryForList("select activity_id from seckill_quota_log_v2 where operation_id=? and type=2 and product_id=? and quantity=? and action='ALLOCATE'",Long.class,operation(i),PRODUCTS[i],QUOTAS[i]);
            if(!rows.isEmpty())result.add(rows.getFirst());
        }
        require(result.isEmpty() || result.size()==6,"Partial/conflicting cutover mapping; investigate before retry");
        return result;
    }
    public List<Long> prepare() {
        return tx.execute(status->{
            // 1、锁定固定旧活动，防止两个发布进程重复创建。旧活动必须已过期且配置未漂移。
            for(int i=0;i<6;i++) {
                var row=db.queryForMap("select * from seckill_equipment where id=? for update",i+1);
                require(((Number)row.get("equipment_id")).intValue()==PRODUCTS[i] &&
                    ((Number)row.get("stock")).intValue()==QUOTAS[i] && ((Number)row.get("flow_version")).intValue()==1 &&
                    new BigDecimal(row.get("seckill_price").toString()).compareTo(BigDecimal.valueOf(PRICES[i]))==0,
                    "Approved source activity changed: "+(i+1));
                var end=db.queryForObject("select end_at from seckill_equipment where id=?",LocalDateTime.class,i+1);
                require(end.atZone(CHINA).toInstant().isBefore(clock.instant()),"Old activity is still active");
            }
            var existing=mapping();
            if(!existing.isEmpty())return existing; // 已提交分配以唯一流水为准，不再扣源库存。
            List<Long> created=new ArrayList<>();
            var placeholder=LocalDateTime.ofInstant(clock.instant().plus(Duration.ofDays(1)),CHINA);
            for(int i=0;i<6;i++) {
                final int index=i;
                var key=new GeneratedKeyHolder();
                db.update(c->{var ps=c.prepareStatement("insert into seckill_equipment(equipment_id,seckill_price,stock,start_at,end_at,status,flow_version) values(?,?,?,?,?,1,2)",Statement.RETURN_GENERATED_KEYS);
                    ps.setInt(1,PRODUCTS[index]);ps.setBigDecimal(2,BigDecimal.valueOf(PRICES[index]));ps.setInt(3,QUOTAS[index]);
                    ps.setObject(4,placeholder);ps.setObject(5,placeholder.plusDays(7));return ps;},key);
                long id=Objects.requireNonNull(key.getKey()).longValue();
                db.update("insert into seckill_stock_v2(type,activity_id,product_id,status,created_at,updated_at) values(2,?,?,'PREPARING',?,?)",
                    id,PRODUCTS[i],LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC),LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC));
                // 2、复用正式分配服务；六项源库存扣减、库存池及流水归属同一个数据库事务。
                inventory.allocateQuota(2,id,null,QUOTAS[i],operation(i));created.add(id);
            }
            return created;
        });
    }
    public Window publish(PrepareGate gates) {
        return tx.execute(status->{
            var ids=mapping();require(ids.size()==6,"Prepare all activities first");
            List<String> states=new ArrayList<>();
            for(long id:ids) states.add(db.queryForObject("select status from seckill_stock_v2 where type=2 and activity_id=? for update",String.class,id));
            if(states.stream().allMatch("OPEN"::equals)) {
                // 发布成功后的重放只读原窗口，不触碰已销售的 Redis 库存或延长活动。
                return new Window(db.queryForObject("select start_at from seckill_equipment where id=?",LocalDateTime.class,ids.getFirst()).atZone(CHINA).toInstant(),
                    db.queryForObject("select end_at from seckill_equipment where id=?",LocalDateTime.class,ids.getFirst()).atZone(CHINA).toInstant());
            }
            require(states.stream().allMatch("PREPARING"::equals),"Unexpected mixed pool states");
            Instant start=clock.instant().plusSeconds(30).truncatedTo(java.time.temporal.ChronoUnit.SECONDS),end=start.plus(Duration.ofDays(7));
            for(int i=0;i<6;i++) {
                long id=ids.get(i);
                require(db.queryForObject("select count(*) from seckill_stock_v2 where type=2 and activity_id=? and product_id=? and total_stock=? and available_stock=? and locked_stock=0 and sold_stock=0 and cache_epoch=1",Integer.class,id,PRODUCTS[i],QUOTAS[i],QUOTAS[i])==1,"Quota changed before publish");
                require(db.queryForObject("select count(*) from seckill_equipment where id=? and equipment_id=? and flow_version=2 and status=1 and seckill_price=?",Integer.class,id,PRODUCTS[i],PRICES[i])==1,"Activity changed before publish");
                // 3、数据库仍 PREPARING，准入会拒绝请求。Redis 可逐项初始化；失败后可安全重试。
                gates.prepare(id,PRODUCTS[i],QUOTAS[i],BigDecimal.valueOf(PRICES[i]).setScale(2).toPlainString(),start.toEpochMilli(),end.toEpochMilli());
                db.update("update seckill_equipment set start_at=?,end_at=? where id=?",LocalDateTime.ofInstant(start,CHINA),LocalDateTime.ofInstant(end,CHINA),id);
            }
            require(clock.instant().isBefore(start),"Publish exceeded launch window; retry while PREPARING");
            // 4、最后一个本地事务同时开放全部新池、停用旧入口；订单历史不变。
            for(int i=0;i<6;i++) {
                require(db.update("update seckill_stock_v2 set status='OPEN',version=version+1,updated_at=? where type=2 and activity_id=? and status='PREPARING'",LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC),ids.get(i))==1,"Pool publication conflict");
                db.update("update seckill_equipment set status=0 where id=? and flow_version=1",i+1);
            }
            return new Window(start,end);
        });
    }
}
