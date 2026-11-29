package com.hm.badminton.seckill.v2;

import com.hm.badminton.seckill.v2.mapper.*;
import com.hm.badminton.seckill.v2.model.*;
import com.hm.badminton.seckill.v2.model.V2States.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import java.time.LocalDateTime;
import java.math.BigDecimal;
import static org.assertj.core.api.Assertions.*;

class SeckillV2LifecycleMapperTest {
    AnnotationConfigApplicationContext context;
    JdbcTemplate jdbc;
    SqlSessionTemplate sql;
    final LocalDateTime now=LocalDateTime.parse("2026-10-13T03:00:00.123");
    @BeforeEach void setup() {
        context=new AnnotationConfigApplicationContext(SeckillV2QuotaTest.Config.class);
        jdbc=context.getBean(JdbcTemplate.class); sql=context.getBean(SqlSessionTemplate.class);
    }
    @AfterEach void close() { context.close(); }
    @AfterAll static void cleanup() { SeckillV2SchemaTest.cleanupMysql(); }
    @ParameterizedTest
    @EnumSource(value=RequestState.class,names={"CLOSED","FAILED"})
    void terminalRequestPreservesInitialReasonAgainstConflictingReplay(RequestState terminal) {
        var mapper=sql.getMapper(SeckillRequestMapper.class);
        RequestRow decision=new RequestRow();
        decision.setRequestId("00000000-0000-0000-0000-000000000001"); decision.setUserId(1L);
        decision.setActivityId(1L); decision.setType(2); decision.setPayloadHash("a".repeat(64));
        decision.setStatus(terminal); decision.setReasonCode("QUEUE_TIMEOUT");
        decision.setAdmittedAt(now); decision.setAdmissionExpireAt(now.plusSeconds(30));
        decision.setRedisEpoch(1L); decision.setCreatedAt(now); decision.setUpdatedAt(now);
        mapper.insertDecisionIfAbsent(decision);
        assertThat(mapper.selectForUpdate(decision.getRequestId()).getReasonCode()).isEqualTo("QUEUE_TIMEOUT");
        decision.setStatus(RequestState.RECEIVED); decision.setUserId(2L); decision.setReasonCode("SOLD_OUT");
        mapper.insertDecisionIfAbsent(decision);
        assertThat(mapper.markOrderCreated(decision.getRequestId(),10L,now)).isZero();
        RequestRow stored=mapper.selectForUpdate(decision.getRequestId());
        assertThat(stored.getStatus()).isEqualTo(terminal);
        assertThat(stored.getReasonCode()).isEqualTo("QUEUE_TIMEOUT");
        assertThat(stored.getUserId()).isEqualTo(1L);
        assertThat(stored.getOrderId()).isNull();
    }
    @Test void qualificationReleaseChecksOriginalOwnerAndCannotUndoPurchase() {
        var mapper=sql.getMapper(SeckillQualificationMapper.class);
        mapper.insertFreeIfAbsent(2,1,1,now);
        assertThat(mapper.occupyIfFree(2,1,1,"first",10,now)).isEqualTo(1);
        assertThat(mapper.occupyIfFree(2,1,1,"second",11,now)).isZero();
        assertThat(mapper.releaseIfOwner(2,1,1,"second",now)).isZero();
        assertThat(mapper.releaseIfOwner(2,1,1,"first",now)).isEqualTo(1);
        assertThat(mapper.occupyIfFree(2,1,1,"second",11,now)).isEqualTo(1);
        assertThat(mapper.releaseIfOwner(2,1,1,"first",now)).isZero();
        assertThat(mapper.purchaseIfOwner(2,1,1,"second",11,now)).isEqualTo(1);
        assertThat(mapper.releaseIfOwner(2,1,1,"second",now)).isZero();
        assertThat(mapper.selectForUpdate(2,1,1).getStatus()).isEqualTo(QualificationState.PURCHASED);
    }
    @Test void stockReservationsAndTerminalCasConserveDedicatedQuota() {
        jdbc.update("insert into seckill_stock_v2(type,activity_id,product_id,total_stock,available_stock,status,created_at,updated_at) values(2,1,5,2,2,'OPEN',?,?)",now,now);
        var stock=sql.getMapper(SeckillStockMapper.class); var reservation=sql.getMapper(SeckillReservationMapper.class);
        var tx=new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        tx.executeWithoutResult(s -> {
            assertThat(stock.reserveIfAvailable(2,1,now)).isEqualTo(1);
            reservation.insertHeld(10,"first",2,1,now);
            assertThat(stock.reserveIfAvailable(2,1,now)).isEqualTo(1);
            reservation.insertHeld(11,"second",2,1,now);
            assertThat(stock.reserveIfAvailable(2,1,now)).isZero();
            assertThat(reservation.confirmIfHeld(10,now)).isEqualTo(1);
            assertThat(stock.confirmIfHeld(2,1,now)).isEqualTo(1);
            assertThat(reservation.releaseIfHeld(10,now)).isZero();
            assertThat(reservation.releaseIfHeld(11,now)).isEqualTo(1);
            assertThat(stock.releaseIfHeld(2,1,now)).isEqualTo(1);
            assertThat(reservation.releaseIfHeld(11,now)).isZero();
        });
        var pool=stock.selectForUpdate(2,1);
        assertThat(pool.getTotalStock()).isEqualTo(2); assertThat(pool.getAvailableStock()).isEqualTo(1);
        assertThat(pool.getLockedStock()).isZero(); assertThat(pool.getSoldStock()).isEqualTo(1);
    }
    @Test void orderTerminalAndVersionGuardsPreventLateCloseOrRevive() {
        var mapper=sql.getMapper(SeckillOrderV2Mapper.class);
        mapper.insert(order(10,"first")); mapper.insert(order(11,"second"));
        assertThat(mapper.markClosingIfWaiting(10,0,"TIMEOUT",now)).isEqualTo(1);
        assertThat(mapper.markPaidIfPayable(10,0,now,now)).isZero();
        assertThat(mapper.markPaidIfPayable(10,1,now,now)).isEqualTo(1);
        assertThat(mapper.markClosedIfClosing(10,2,"TIMEOUT",now)).isZero();
        assertThat(mapper.markClosingIfWaiting(11,0,"USER_CANCEL",now)).isEqualTo(1);
        assertThat(mapper.markClosedIfClosing(11,1,"USER_CANCEL",now)).isEqualTo(1);
        assertThat(mapper.markPaidIfPayable(11,2,now,now)).isZero();
        assertThat(mapper.selectForUpdate(10).getStatus()).isEqualTo(OrderState.PAID);
        assertThat(mapper.selectByRequestId("second").getStatus()).isEqualTo(OrderState.CLOSED);
    }
    @Test void cancellationRecoveryUsesRetryAndLeaseScheduleBeforePaymentDeadline() {
        var mapper=sql.getMapper(SeckillOrderV2Mapper.class);
        for (long id=10;id<=15;id++) mapper.insert(order(id,"request-"+id));
        mapper.markClosingIfWaiting(10,0,"USER_CANCEL",now);
        mapper.markClosingIfWaiting(12,0,"USER_CANCEL",now);
        mapper.markClosingIfWaiting(13,0,"USER_CANCEL",now);
        jdbc.update("update seckill_order_v2 set close_next_retry_at=? where id=12",now.plusSeconds(30));
        jdbc.update("update seckill_order_v2 set close_lease_token='active',close_lease_until=? where id=13",now.plusSeconds(30));
        jdbc.update("update seckill_order_v2 set pay_expire_at=?,close_check_at=? where id in (14,15)",now.minusSeconds(1),now);
        mapper.markPaidIfPayable(15,0,now.minusSeconds(2),now);

        assertThat(mapper.listCloseDue(now,100)).extracting(OrderRow::getId).containsExactlyInAnyOrder(10L,14L);
        jdbc.update("update seckill_order_v2 set close_next_retry_at=? where id=10",now.plusSeconds(30));
        assertThat(mapper.listCloseDue(now,100)).extracting(OrderRow::getId).containsExactly(14L);
        assertThat(mapper.listCloseDue(now.plusSeconds(30),100)).extracting(OrderRow::getId)
                .containsExactlyInAnyOrder(10L,12L,13L,14L);
    }
    @Test void timeoutPublishLeaseCannotOverwriteDoneOrUseStaleToken() {
        var mapper=sql.getMapper(SeckillOrderV2Mapper.class); mapper.insert(order(10,"first"));
        assertThat(mapper.claimTimeout(10,"lease-1",now.plusSeconds(30),now)).isEqualTo(1);
        assertThat(mapper.claimTimeout(10,"lease-2",now.plusSeconds(60),now.plusSeconds(1))).isZero();
        assertThat(mapper.completeTimeoutPublish(10,"lease-2",now)).isZero();
        assertThat(mapper.claimTimeout(10,"lease-2",now.plusSeconds(61),now.plusSeconds(31))).isEqualTo(1);
        assertThat(mapper.completeTimeoutPublish(10,"lease-1",now.plusSeconds(32))).isZero();
        assertThat(mapper.markPaidIfPayable(10,0,now,now.plusSeconds(32))).isEqualTo(1);
        assertThat(mapper.completeTimeoutPublish(10,"lease-2",now.plusSeconds(33))).isZero();
        assertThat(mapper.selectForUpdate(10).getTimeoutPublishState()).isEqualTo(TimeoutPublishState.DONE);
    }
    @Test void lifecycleFailureRollsBackAllPriorStockAndReservationChanges() {
        jdbc.update("insert into seckill_stock_v2(type,activity_id,product_id,total_stock,available_stock,status,created_at,updated_at) values(2,1,5,1,1,'OPEN',?,?)",now,now);
        var tx=new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            sql.getMapper(SeckillStockMapper.class).reserveIfAvailable(2,1,now);
            sql.getMapper(SeckillReservationMapper.class).insertHeld(10,"first",2,1,now);
            throw new IllegalStateException("later transaction failure");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("select available_stock from seckill_stock_v2",Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from seckill_reservation_v2",Integer.class)).isZero();
    }
    OrderRow order(long id,String request) {
        OrderRow order=new OrderRow(); order.setId(id); order.setRequestId(request); order.setOrderNo("SK"+id);
        order.setType(2); order.setActivityId(1L); order.setUserId(1L); order.setProductId(5L);
        order.setProductSnapshot("{\"productName\":\"测试球拍\"}"); order.setQuantity(1); order.setAmount(new BigDecimal("99.90"));
        order.setCurrency("CNY"); order.setStatus(OrderState.WAIT_PAY); order.setPayExpireAt(now.plusMinutes(15));
        order.setCloseCheckAt(now.plusMinutes(15).plusSeconds(10)); order.setTimeoutEventId("timeout:"+id);
        order.setCreatedAt(now); order.setUpdatedAt(now); return order;
    }
}
