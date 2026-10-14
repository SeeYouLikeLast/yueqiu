package com.hm.badminton.seckill.v2;

import com.hm.badminton.seckill.v2.payment.*;
import com.hm.badminton.seckill.v2.mq.*;
import com.hm.badminton.seckill.v2.support.*;
import java.time.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import static org.assertj.core.api.Assertions.*;

class SeckillV2CloseTest {
    JdbcTemplate jdbc; MockPaymentService provider; SeckillV2CloseService close;
    @BeforeEach void setup() throws Exception {
        jdbc=SeckillV2SchemaTest.database();var tx=new DataSourceTransactionManager(jdbc.getDataSource());
        var clock=new SeckillV2Clock(Clock.systemUTC());var ids=new SeckillV2IdAllocator(jdbc,tx);
        provider=new MockPaymentService(jdbc,tx,clock);
        var payments=new SeckillV2PaymentService(jdbc,tx,clock,ids,provider,new SeckillV2MailTaskRepository(jdbc));
        close=new SeckillV2CloseService(jdbc,tx,clock,ids,provider,payments);
        var t=clock.utcNow();
        jdbc.update("insert into seckill_request_v2(request_id,user_id,activity_id,type,order_id,payload_hash,status,admitted_at,admission_expire_at,redis_epoch,created_at,updated_at) values('request-10',1,1,2,10,?,'ORDER_CREATED',?,?,1,?,?)","a".repeat(64),t.minusSeconds(30),t,t,t);
        jdbc.update("insert into seckill_stock_v2(type,activity_id,product_id,total_stock,available_stock,locked_stock,status,created_at,updated_at) values(2,1,5,1,0,1,'OPEN',?,?)",t,t);
        jdbc.update("insert into seckill_qualification_v2(type,activity_id,user_id,status,owner_request_id,order_id,created_at,updated_at) values(2,1,1,'HELD','request-10',10,?,?)",t,t);
        jdbc.update("insert into seckill_order_v2(id,request_id,order_no,type,activity_id,user_id,product_id,product_snapshot,quantity,amount,currency,status,pay_expire_at,close_check_at,timeout_event_id,created_at,updated_at) values(10,'request-10','SK10',2,1,1,5,'{}',1,99.00,'CNY','WAIT_PAY',?,?,'timeout:10',?,?)",t.minusSeconds(1),t,t,t);
        jdbc.update("insert into seckill_reservation_v2(order_id,request_id,type,activity_id,quantity,state,created_at,updated_at) values(10,'request-10',2,1,1,'HELD',?,?)",t,t);
    }
    @AfterAll static void cleanup(){SeckillV2SchemaTest.cleanupMysql();}
    String value(String table,String col){return jdbc.queryForObject("select "+col+" from "+table,String.class);}
    @Test void absentProviderTombstonePermitsOneDefinitiveRelease() {
        assertThat(close.closeExpiredOrder(10,Instant.now())).isEqualTo("CLOSED");
        assertThat(close.closeExpiredOrder(10,Instant.now())).isEqualTo("CLOSED");
        assertThat(provider.query("SKPAY10").status()).isEqualTo("CLOSED");
        assertThat(value("seckill_order_v2","status")).isEqualTo("CLOSED");
        assertThat(value("seckill_reservation_v2","state")).isEqualTo("RELEASED");
        assertThat(value("seckill_qualification_v2","status")).isEqualTo("FREE");
        assertThat(value("seckill_request_v2","redis_action")).isEqualTo("RELEASE");
        assertThat(jdbc.queryForObject("select available_stock from seckill_stock_v2",Integer.class)).isEqualTo(1);
    }
    @Test void uncertainProviderRetainsHeldResourcesAndSchedulesRetry() {
        var tx=new DataSourceTransactionManager(jdbc.getDataSource());var clock=new SeckillV2Clock(Clock.systemUTC());
        var unknown=new MockPaymentService(jdbc,tx,clock){@Override public Fact closeOrSeal(String no){throw new IllegalStateException("transport unknown");}};
        var ids=new SeckillV2IdAllocator(jdbc,tx);
        var service=new SeckillV2CloseService(jdbc,tx,clock,ids,unknown,
            new SeckillV2PaymentService(jdbc,tx,clock,ids,unknown,new SeckillV2MailTaskRepository(jdbc)));
        assertThat(service.closeExpiredOrder(10,Instant.now())).isEqualTo("CLOSING");
        assertThat(value("seckill_order_v2","status")).isEqualTo("CLOSING");
        assertThat(value("seckill_reservation_v2","state")).isEqualTo("HELD");
        assertThat(jdbc.queryForObject("select close_next_retry_at from seckill_order_v2",LocalDateTime.class)).isAfter(clock.utcNow());
    }
    @Test void missingTimeoutPublishIsRecoveredByDatabaseScan() {
        jdbc.update("update seckill_order_v2 set close_check_at=? where id=10",LocalDateTime.now(ZoneOffset.UTC).plusSeconds(20));
        var timeout=new SeckillV2TimeoutService(jdbc,new SeckillV2Clock(Clock.systemUTC()),
            message -> SeckillV2TimeoutPublisher.State.UNKNOWN,close);
        timeout.dispatchDue(10);
        assertThat(value("seckill_order_v2","timeout_publish_state")).isEqualTo("PENDING");
        jdbc.update("update seckill_order_v2 set close_check_at=? where id=10",LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1));
        timeout.reconcileExpired(10);
        assertThat(value("seckill_order_v2","status")).isEqualTo("CLOSED");
    }
}
