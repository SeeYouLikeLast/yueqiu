package com.hm.badminton.seckill.v2;

import com.hm.badminton.seckill.v2.ops.EquipmentV2Cutover;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import com.hm.badminton.seckill.v2.service.SeckillV2InventoryService;
import java.time.*;
import static org.assertj.core.api.Assertions.*;

class EquipmentV2CutoverTest {
    AnnotationConfigApplicationContext context;
    JdbcTemplate db;
    EquipmentV2Cutover cutover;
    @BeforeEach void setup() {
        context = new AnnotationConfigApplicationContext(SeckillV2QuotaTest.Config.class);
        db = context.getBean(JdbcTemplate.class);
        db.execute("alter table seckill_equipment alter column id bigint auto_increment");
        db.execute("alter table seckill_equipment add seckill_price decimal(10,2)");
        db.execute("create table equipment(id bigint primary key,stock int,status int)");
        db.execute("create table order_seckill_equipment(id bigint primary key,seckill_id bigint)");
        int[] quantities={17,20,23,25,29,32};
        int[] products={1,4,7,10,13,16};
        int[] prices={64,49,56,71,114,64};
        for(int i=0;i<6;i++) {
            db.update("insert into equipment values(?,80,1)",products[i]);
            db.update("insert into seckill_equipment(id,equipment_id,stock,status,start_at,end_at,flow_version,seckill_price) values(?,?,?,1,'2026-07-12','2026-10-11',1,?)",i+1,products[i],quantities[i],prices[i]);
            db.update("insert into order_seckill_equipment values(?,?)",i+1,i+1);
        }
        cutover=new EquipmentV2Cutover(db,context.getBean(DataSourceTransactionManager.class),
            context.getBean(SeckillV2InventoryService.class),Clock.fixed(Instant.parse("2026-11-02T09:00:00Z"),ZoneOffset.UTC));
    }
    @AfterEach void close(){context.close();}
    @Test void movesOnlyEquipmentQuotaAndReplayDoesNotDeductAgain() {
        var ids=cutover.prepare();
        assertThat(ids).hasSize(6);
        assertThat(cutover.prepare()).isEqualTo(ids);
        assertThat(db.queryForObject("select sum(stock) from equipment",Integer.class)).isEqualTo(334);
        assertThat(db.queryForObject("select sum(total_stock) from seckill_stock_v2 where type=2",Integer.class)).isEqualTo(146);
        assertThat(db.queryForObject("select count(*) from seckill_stock_v2 where type=1",Integer.class)).isZero();
        assertThat(db.queryForObject("select count(*) from order_seckill_equipment",Integer.class)).isEqualTo(6);
        assertThat(db.queryForObject("select count(*) from seckill_equipment where id between 1 and 6 and flow_version=1 and status=1",Integer.class)).isEqualTo(6);
    }
    @Test void insufficientLastProductRollsBackAllSixAllocations() {
        db.update("update equipment set stock=1 where id=16");
        assertThatThrownBy(cutover::prepare).isInstanceOf(IllegalStateException.class);
        assertThat(db.queryForObject("select stock from equipment where id=1",Integer.class)).isEqualTo(80);
        assertThat(db.queryForObject("select count(*) from seckill_quota_log_v2",Integer.class)).isZero();
        assertThat(db.queryForObject("select count(*) from seckill_equipment where flow_version=2",Integer.class)).isZero();
    }
    @Test void changedPriceCannotSilentlyChangeApprovedCampaign() {
        db.update("update seckill_equipment set seckill_price=1 where id=6");
        assertThatThrownBy(cutover::prepare).isInstanceOf(IllegalStateException.class);
        assertThat(db.queryForObject("select count(*) from seckill_stock_v2",Integer.class)).isZero();
    }
    @Test void redisFailureLeavesAllNewActivitiesClosedAndOldRowsIntact() {
        cutover.prepare();
        assertThatThrownBy(()->cutover.publish((a,p,q,price,start,end)->{throw new IllegalStateException("Redis unavailable");}))
            .isInstanceOf(IllegalStateException.class);
        assertThat(db.queryForObject("select count(*) from seckill_stock_v2 where status='PREPARING'",Integer.class)).isEqualTo(6);
        assertThat(db.queryForObject("select status from seckill_equipment where id=1",Integer.class)).isEqualTo(1);
    }
    @Test void publishOpensSevenDaysAndReplayNeverResetsDeadlineOrStock() {
        cutover.prepare();
        var window=cutover.publish((a,p,q,price,start,end)->{});
        assertThat(Duration.between(window.start(),window.end())).isEqualTo(Duration.ofDays(7));
        assertThat(window.start()).isAfter(Instant.parse("2026-11-02T09:00:00Z"));
        assertThat(db.queryForObject("select count(*) from seckill_equipment where id between 1 and 6 and status=0",Integer.class)).isEqualTo(6);
        assertThat(cutover.publish((a,p,q,price,start,end)->{throw new AssertionError("Do not reinitialize live Redis");})).isEqualTo(window);
    }
}
