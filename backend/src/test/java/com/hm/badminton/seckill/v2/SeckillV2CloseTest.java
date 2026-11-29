package com.hm.badminton.seckill.v2;

import com.hm.badminton.seckill.v2.payment.*;
import com.hm.badminton.seckill.v2.mq.*;
import com.hm.badminton.seckill.v2.support.*;
import com.hm.badminton.config.SeckillV2Properties;
import java.time.*;
import java.math.BigDecimal;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import static org.assertj.core.api.Assertions.*;

class SeckillV2CloseTest {
    JdbcTemplate jdbc; MockPaymentService provider; SeckillV2CloseService close; SeckillV2RecoveryLedger recovery;
    @BeforeEach void setup() throws Exception {
        jdbc=SeckillV2SchemaTest.database();var tx=new DataSourceTransactionManager(jdbc.getDataSource());
        var clock=new SeckillV2Clock(Clock.systemUTC());var ids=new SeckillV2IdAllocator(jdbc,tx);
        provider=new MockPaymentService(jdbc,tx,clock);
        var payments=new SeckillV2PaymentService(jdbc,tx,clock,ids,provider,new SeckillV2MailTaskRepository(jdbc));
        recovery=new SeckillV2RecoveryLedger(jdbc,tx,clock,ids,new SeckillV2Properties());
        close=new SeckillV2CloseService(jdbc,tx,clock,ids,provider,payments,recovery);
        var t=clock.utcNow();
        jdbc.update("insert into seckill_request_v2(request_id,user_id,activity_id,type,order_id,payload_hash,status,admitted_at,admission_expire_at,redis_epoch,created_at,updated_at) values('request-10',1,1,2,10,?,'ORDER_CREATED',?,?,1,?,?)","a".repeat(64),t.minusSeconds(30),t,t,t);
        jdbc.update("insert into seckill_stock_v2(type,activity_id,product_id,total_stock,available_stock,locked_stock,status,created_at,updated_at) values(2,1,5,1,0,1,'OPEN',?,?)",t,t);
        jdbc.update("insert into seckill_qualification_v2(type,activity_id,user_id,status,owner_request_id,order_id,created_at,updated_at) values(2,1,1,'HELD','request-10',10,?,?)",t,t);
        jdbc.update("insert into seckill_order_v2(id,request_id,order_no,type,activity_id,user_id,product_id,product_snapshot,quantity,amount,currency,status,pay_expire_at,close_check_at,timeout_event_id,created_at,updated_at) values(10,'request-10','SK10',2,1,1,5,'{}',1,99.00,'CNY','WAIT_PAY',?,?,'timeout:10',?,?)",t.minusSeconds(1),t,t,t);
        jdbc.update("insert into seckill_reservation_v2(order_id,request_id,type,activity_id,quantity,state,created_at,updated_at) values(10,'request-10',2,1,1,'HELD',?,?)",t,t);
    }
    @AfterAll static void cleanup(){SeckillV2SchemaTest.cleanupMysql();}
    String value(String table,String col){return jdbc.queryForObject("select "+col+" from "+table,String.class);}
    @Test void publicationRetryAckResolvesOnlyItsPriorDiagnostic() {
        jdbc.update("update seckill_order_v2 set close_check_at=? where id=10",LocalDateTime.now(ZoneOffset.UTC).plusSeconds(60));
        var fail=new java.util.concurrent.atomic.AtomicBoolean(true);
        var timeout=new SeckillV2TimeoutService(jdbc,new SeckillV2Clock(Clock.systemUTC()),message->{
            if(fail.get())throw new IllegalStateException("controlled transport failure");return SeckillV2TimeoutPublisher.State.ACK;
        },close,recovery);
        timeout.dispatchDue(1);
        assertThat(jdbc.queryForObject("select status from seckill_recovery_task where task_key='timeout-publish:10'",String.class)).isEqualTo("PENDING");
        jdbc.update("update seckill_order_v2 set timeout_next_publish_at=null");fail.set(false);timeout.dispatchDue(1);
        assertThat(value("seckill_order_v2","timeout_publish_state")).isEqualTo("PUBLISHED");
        assertThat(jdbc.queryForObject("select status from seckill_recovery_task where task_key='timeout-publish:10'",String.class)).isEqualTo("DONE");
    }
    @Test void absentProviderTombstonePermitsOneDefinitiveRelease() {
        recovery.defer("timeout-publish:10","TIMEOUT","10","PUBLISH_PENDING","TIMEOUT_PUBLISH_FAILED",next->{});
        assertThat(close.closeExpiredOrder(10,Instant.now())).isEqualTo("CLOSED");
        assertThat(close.closeExpiredOrder(10,Instant.now())).isEqualTo("CLOSED");
        assertThat(provider.query("SKPAY10").status()).isEqualTo("CLOSED");
        assertThat(value("seckill_order_v2","status")).isEqualTo("CLOSED");
        assertThat(value("seckill_reservation_v2","state")).isEqualTo("RELEASED");
        assertThat(value("seckill_qualification_v2","status")).isEqualTo("FREE");
        assertThat(value("seckill_request_v2","redis_action")).isEqualTo("RELEASE");
        assertThat(jdbc.queryForObject("select available_stock from seckill_stock_v2",Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select status from seckill_recovery_task where task_key='timeout-publish:10'",String.class)).isEqualTo("DONE");
    }
    @Test void scheduledTimeoutWorkersHonorBatchOneAcrossSuccessiveTicks() {
        secondOrderAndPoisonFirst();
        var clock=new SeckillV2Clock(Clock.systemUTC());
        jdbc.update("update seckill_order_v2 set close_check_at=?",clock.utcNow().plusMinutes(1));
        var timeout=new SeckillV2TimeoutService(jdbc,clock,m->SeckillV2TimeoutPublisher.State.ACK,close,recovery);
        var settings=new SeckillV2Properties();settings.setBatchSize(1);
        org.springframework.test.util.ReflectionTestUtils.setField(timeout,"properties",settings);
        timeout.dispatchScheduled();
        assertThat(jdbc.queryForObject("select count(*) from seckill_order_v2 where timeout_publish_state='PUBLISHED'",Integer.class)).isEqualTo(1);
        timeout.dispatchScheduled();
        assertThat(jdbc.queryForObject("select count(*) from seckill_order_v2 where timeout_publish_state='PUBLISHED'",Integer.class)).isEqualTo(2);
        jdbc.update("update seckill_order_v2 set close_check_at=?",clock.utcNow().minusSeconds(1));
        timeout.reconcileScheduled();
        assertThat(jdbc.queryForObject("select status from seckill_order_v2 where id=20",String.class)).isEqualTo("WAIT_PAY");
        timeout.reconcileScheduled();
        assertThat(jdbc.queryForObject("select status from seckill_order_v2 where id=20",String.class)).isEqualTo("CLOSED");
    }
    @Test void uncertainProviderRetainsHeldResourcesAndSchedulesRetry() {
        var tx=new DataSourceTransactionManager(jdbc.getDataSource());var clock=new SeckillV2Clock(Clock.systemUTC());
        var unknown=new MockPaymentService(jdbc,tx,clock){@Override public Fact closeOrSeal(String no){throw new IllegalStateException("transport unknown");}};
        var ids=new SeckillV2IdAllocator(jdbc,tx);
        var service=new SeckillV2CloseService(jdbc,tx,clock,ids,unknown,
            new SeckillV2PaymentService(jdbc,tx,clock,ids,unknown,new SeckillV2MailTaskRepository(jdbc)),recovery);
        assertThat(service.closeExpiredOrder(10,Instant.now())).isEqualTo("CLOSING");
        assertThat(value("seckill_order_v2","status")).isEqualTo("CLOSING");
        assertThat(value("seckill_reservation_v2","state")).isEqualTo("HELD");
        assertThat(jdbc.queryForObject("select close_next_retry_at from seckill_order_v2",LocalDateTime.class)).isAfter(clock.utcNow());
        assertThat(jdbc.queryForObject("select attempts from seckill_recovery_task where task_key='timeout-close:10'",Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select last_error_code from seckill_recovery_task where task_key='timeout-close:10'",String.class)).isEqualTo("PROVIDER_CLOSE_UNKNOWN");
        jdbc.update("update seckill_recovery_task set created_at=?,attempts=15 where task_key='timeout-close:10'",clock.utcNow().minusMinutes(6));
        jdbc.update("update seckill_order_v2 set close_next_retry_at=? where id=10",clock.utcNow().minusSeconds(1));
        assertThat(service.closeExpiredOrder(10,Instant.now())).isEqualTo("CLOSING");
        assertThat(jdbc.queryForObject("select attempts from seckill_recovery_task where task_key='timeout-close:10'",Integer.class)).isEqualTo(16);
        assertThat(jdbc.queryForObject("select status from seckill_recovery_task where task_key='timeout-close:10'",String.class)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("select audit_note from seckill_recovery_task where task_key='timeout-close:10'",String.class)).contains("ALERT_PROLONGED");
        var next=jdbc.queryForObject("select close_next_retry_at from seckill_order_v2 where id=10",LocalDateTime.class);
        assertThat(next).isAfter(clock.utcNow().plusSeconds(299)).isBefore(clock.utcNow().plusSeconds(302));
        assertThat(value("seckill_reservation_v2","state")).isEqualTo("HELD");
    }
    @Test void missingTimeoutPublishIsRecoveredByDatabaseScan() {
        jdbc.update("update seckill_order_v2 set close_check_at=? where id=10",LocalDateTime.now(ZoneOffset.UTC).plusSeconds(20));
        var timeout=new SeckillV2TimeoutService(jdbc,new SeckillV2Clock(Clock.systemUTC()),
            message -> SeckillV2TimeoutPublisher.State.UNKNOWN,close,recovery);
        timeout.dispatchDue(10);
        assertThat(value("seckill_order_v2","timeout_publish_state")).isEqualTo("PENDING");
        jdbc.update("update seckill_order_v2 set close_check_at=? where id=10",LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1));
        timeout.reconcileExpired(10);
        assertThat(value("seckill_order_v2","status")).isEqualTo("CLOSED");
    }
    @Test void failingFirstOrderDoesNotBlockSecondInExpiredDispatchPath() {
        secondOrderAndPoisonFirst();
        var timeout=new SeckillV2TimeoutService(jdbc,new SeckillV2Clock(Clock.systemUTC()),
            message -> SeckillV2TimeoutPublisher.State.UNKNOWN,close,recovery);
        timeout.dispatchDue(10);
        assertPoisonHeldAndSecondClosed();
        assertThat(jdbc.queryForObject("select timeout_next_publish_at from seckill_order_v2 where id=10",LocalDateTime.class))
            .isAfter(LocalDateTime.now(ZoneOffset.UTC));
    }
    @Test void failingFirstOrderDoesNotBlockSecondInDatabaseReconcilePath() {
        secondOrderAndPoisonFirst();
        var timeout=new SeckillV2TimeoutService(jdbc,new SeckillV2Clock(Clock.systemUTC()),
            message -> SeckillV2TimeoutPublisher.State.UNKNOWN,close,recovery);
        timeout.reconcileExpired(10);
        assertPoisonHeldAndSecondClosed();
        assertThat(jdbc.queryForObject("select timeout_next_publish_at from seckill_order_v2 where id=10",LocalDateTime.class))
            .isAfter(LocalDateTime.now(ZoneOffset.UTC));
    }
    private void secondOrderAndPoisonFirst() {
        var t=LocalDateTime.now(ZoneOffset.UTC);
        jdbc.update("update seckill_stock_v2 set total_stock=2,locked_stock=2 where activity_id=1");
        jdbc.update("insert into seckill_request_v2(request_id,user_id,activity_id,type,order_id,payload_hash,status,admitted_at,admission_expire_at,redis_epoch,created_at,updated_at) values('request-20',2,1,2,20,?,'ORDER_CREATED',?,?,1,?,?)",
            "b".repeat(64),t.minusSeconds(30),t,t,t);
        jdbc.update("insert into seckill_qualification_v2(type,activity_id,user_id,status,owner_request_id,order_id,created_at,updated_at) values(2,1,2,'HELD','request-20',20,?,?)",t,t);
        jdbc.update("insert into seckill_order_v2(id,request_id,order_no,type,activity_id,user_id,product_id,product_snapshot,quantity,amount,currency,status,pay_expire_at,close_check_at,timeout_event_id,created_at,updated_at) values(20,'request-20','SK20',2,1,2,5,'{}',1,99.00,'CNY','WAIT_PAY',?,?,'timeout:20',?,?)",
            t.minusSeconds(1),t.minusSeconds(1),t,t);
        jdbc.update("insert into seckill_reservation_v2(order_id,request_id,type,activity_id,quantity,state,created_at,updated_at) values(20,'request-20',2,1,1,'HELD',?,?)",t,t);
        provider.createOrGet(new MockPaymentService.CreateCommand("SKPAY10",10,1,new BigDecimal("99.00"),"CNY",t.minusSeconds(1).toInstant(ZoneOffset.UTC)));
        // 1、测试专用外部 SUCCESS 事实强迫第一笔进入 T-pay，而缺 users 表使邮件快照失败。
        jdbc.update("update mock_payment_v2 set status='SUCCESS',provider_trade_no='SKTRADEPOISON',paid_at=?,callback_event_id='mock-paid:SKPAY10' where merchant_payment_no='SKPAY10'",t);
    }
    private void assertPoisonHeldAndSecondClosed() {
        assertThat(jdbc.queryForObject("select status from seckill_order_v2 where id=10",String.class)).isEqualTo("CLOSING");
        assertThat(jdbc.queryForObject("select state from seckill_reservation_v2 where order_id=10",String.class)).isEqualTo("HELD");
        assertThat(jdbc.queryForObject("select status from seckill_order_v2 where id=20",String.class)).isEqualTo("CLOSED");
        assertThat(jdbc.queryForObject("select state from seckill_reservation_v2 where order_id=20",String.class)).isEqualTo("RELEASED");
        assertThat(jdbc.queryForObject("select locked_stock from seckill_stock_v2",Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select last_error_code from seckill_recovery_task where task_key='timeout-close:10'",String.class))
            .isEqualTo("TIMEOUT_CLOSE_FAILED");
        assertThat(jdbc.queryForObject("select close_next_retry_at from seckill_order_v2 where id=10",LocalDateTime.class))
            .isAfter(LocalDateTime.now(ZoneOffset.UTC));
    }
}
