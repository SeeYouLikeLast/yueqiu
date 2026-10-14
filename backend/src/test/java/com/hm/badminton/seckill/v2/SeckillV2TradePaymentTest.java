package com.hm.badminton.seckill.v2;

import com.hm.badminton.seckill.v2.payment.*;
import com.hm.badminton.seckill.v2.support.*;
import com.hm.badminton.seckill.v2.service.SeckillV2OrderStateReader;
import com.hm.badminton.seckill.v2.mq.SeckillV2MessageQuarantine;
import java.math.BigDecimal;
import java.time.*;
import java.util.Map;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import static org.assertj.core.api.Assertions.*;

class SeckillV2TradePaymentTest {
    JdbcTemplate jdbc; MockPaymentService provider; SeckillV2PaymentService payments;
    final Instant now=Instant.now();
    @BeforeEach void setup() throws Exception {
        jdbc=SeckillV2SchemaTest.database(); var tx=new DataSourceTransactionManager(jdbc.getDataSource());
        var clock=new SeckillV2Clock(Clock.systemUTC());
        var ids=new SeckillV2IdAllocator(jdbc,tx);
        provider=new MockPaymentService(jdbc,tx,clock);
        payments=new SeckillV2PaymentService(jdbc,tx,clock,ids,provider,new SeckillV2MailTaskRepository(jdbc));
        jdbc.execute("create table users(id bigint primary key,email varchar(128))");
        jdbc.update("insert into users values(1,'buyer@example.test')");
        var t=LocalDateTime.ofInstant(now,ZoneOffset.UTC);
        jdbc.update("insert into seckill_request_v2(request_id,user_id,activity_id,type,order_id,payload_hash,status,admitted_at,admission_expire_at,redis_epoch,created_at,updated_at) values('request-10',1,1,2,10,?,'ORDER_CREATED',?,?,1,?,?)",
            "a".repeat(64),t.minusSeconds(10),t.plusSeconds(20),t,t);
        jdbc.update("insert into seckill_stock_v2(type,activity_id,product_id,total_stock,available_stock,locked_stock,status,created_at,updated_at) values(2,1,5,1,0,1,'OPEN',?,?)",t,t);
        jdbc.update("insert into seckill_qualification_v2(type,activity_id,user_id,status,owner_request_id,order_id,created_at,updated_at) values(2,1,1,'HELD','request-10',10,?,?)",t,t);
        jdbc.update("insert into seckill_order_v2(id,request_id,order_no,type,activity_id,user_id,product_id,product_snapshot,quantity,amount,currency,status,pay_expire_at,close_check_at,timeout_event_id,created_at,updated_at) values(10,'request-10','SK10',2,1,1,5,?,1,99.00,'CNY','WAIT_PAY',?,?,'timeout:10',?,?)",
            "{\"productName\":\"Racket\"}",t.plusMinutes(15),t.plusMinutes(15).plusSeconds(7),t,t);
        jdbc.update("insert into seckill_reservation_v2(order_id,request_id,type,activity_id,quantity,state,created_at,updated_at) values(10,'request-10',2,1,1,'HELD',?,?)",t,t);
    }
    @AfterAll static void cleanup(){SeckillV2SchemaTest.cleanupMysql();}
    MockPaymentService.Fact paid() {
        provider.createOrGet(new MockPaymentService.CreateCommand("SKPAY10",10,1,new BigDecimal("99.00"),"CNY",now.plusSeconds(900)));
        return provider.confirm(1,"SKPAY10","00000000-0000-0000-0000-000000000010");
    }
    int count(String table){return jdbc.queryForObject("select count(*) from "+table,Integer.class);}
    String state(String table,String column){return jdbc.queryForObject("select "+column+" from "+table,String.class);}
    @Test void paidFactConfirmsAllResourcesAndCreatesOneMailSnapshot() {
        var fact=paid();
        assertThat(payments.confirmTrusted(fact)).isEqualTo("PAID");
        assertThat(payments.confirmTrusted(fact)).isEqualTo("PAID");
        assertThat(state("seckill_order_v2","status")).isEqualTo("PAID");
        assertThat(state("seckill_reservation_v2","state")).isEqualTo("CONFIRMED");
        assertThat(state("seckill_qualification_v2","status")).isEqualTo("PURCHASED");
        assertThat(state("seckill_payment_v2","status")).isEqualTo("SUCCESS");
        assertThat(state("seckill_request_v2","redis_action")).isEqualTo("CONFIRM");
        assertThat(jdbc.queryForObject("select sold_stock from seckill_stock_v2",Integer.class)).isEqualTo(1);
        assertThat(count("seckill_mail_task")).isEqualTo(1);
        assertThat(state("seckill_mail_task","recipient")).isEqualTo("buyer@example.test");
        var status=new SeckillV2OrderStateReader(jdbc).read(10);
        assertThat(status.paymentStatus()).isEqualTo("SUCCESS");
        assertThat(status.emailStatus()).isEqualTo("WAITING");
        assertThat(status.releasePending()).isFalse();
    }
    @Test void paymentReadAndReconcileHideOtherUsersOrders() {
        var payment=payments.createPayment(1,10);
        assertThat(payment.merchantPaymentNo()).isEqualTo("SKPAY10");
        assertThat(payment.canConfirm()).isTrue();
        assertThatThrownBy(() -> payments.getPayment(2,Long.parseLong(payment.paymentId())))
            .isInstanceOf(com.hm.badminton.common.BusinessException.class)
            .extracting("code").isEqualTo(404);
        assertThatThrownBy(() -> payments.reconcile(2,Long.parseLong(payment.paymentId())))
            .isInstanceOf(com.hm.badminton.common.BusinessException.class)
            .extracting("code").isEqualTo(404);
    }
    @Test void providerCloseTombstoneImmediatelyDisablesCreatedCashier() {
        provider.closeOrSeal("SKPAY10");
        var payment=payments.createPayment(1,10);
        assertThat(payment.status()).isEqualTo("CLOSED");
        assertThat(payment.canConfirm()).isFalse();
    }
    @Test void creatingPaymentIsRecoveredUsingItsOriginalMerchantNumber() {
        var t=LocalDateTime.now(ZoneOffset.UTC);
        jdbc.update("insert into seckill_payment_v2(id,order_id,merchant_payment_no,amount,currency,status,expire_at,created_at,updated_at) values(77,10,'SKPAY10',99.00,'CNY','CREATING',?,?,?)",t.plusMinutes(15),t,t);
        new SeckillV2PaymentRecoveryService(jdbc,new SeckillV2Clock(Clock.systemUTC()),provider,payments).recoverDue(10);
        assertThat(provider.query("SKPAY10").status()).isEqualTo("CREATED");
        assertThat(state("seckill_payment_v2","status")).isEqualTo("WAITING");
        assertThat(count("seckill_payment_v2")).isEqualTo(1);
    }
    @Test void mailInsertFailureRollsBackEntireTradeButKeepsProviderPaid() {
        var fact=paid();
        jdbc.execute("alter table seckill_mail_task add constraint reject_mail check(order_id <> 10)");
        assertThatThrownBy(() -> payments.confirmTrusted(fact)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(state("seckill_order_v2","status")).isEqualTo("WAIT_PAY");
        assertThat(state("seckill_reservation_v2","state")).isEqualTo("HELD");
        assertThat(state("seckill_qualification_v2","status")).isEqualTo("HELD");
        assertThat(jdbc.queryForObject("select locked_stock from seckill_stock_v2",Integer.class)).isEqualTo(1);
        assertThat(count("seckill_payment_v2")).isZero();
        assertThat(provider.query("SKPAY10").status()).isEqualTo("SUCCESS");
    }
    @Test void callbackRejectsAmountMismatchAndReplaysTheSamePaidFact() throws Exception {
        var fact=paid();var signature=new PaymentCallbackSignature("mock-v1","test-secret",Clock.systemUTC());
        var callback=new SeckillV2CallbackService(new ObjectMapper(),signature,provider,payments,
            new SeckillV2MessageQuarantine(jdbc,new SeckillV2IdAllocator(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()))));
        long second=Instant.now().getEpochSecond();String nonce="00000000-0000-0000-0000-000000000010";
        String path="/internal/seckill/v2/payment-notifications";
        var fields=Map.of("eventId",fact.callbackEventId(),"merchantPaymentNo",fact.merchantPaymentNo(),
            "providerTradeNo",fact.providerTradeNo(),"amount","99.01","currency","CNY",
            "status","SUCCESS","paidAt",SeckillV2Clock.toInstant(fact.paidAt()).toEpochMilli());
        byte[] bad=new ObjectMapper().writeValueAsBytes(fields);
        String badSig=signature.sign(second,nonce,"POST",path,bad);
        assertThatThrownBy(() -> callback.notify("mock-v1",Long.toString(second),nonce,badSig,bad))
            .isInstanceOf(IllegalStateException.class);
        assertThat(state("seckill_order_v2","status")).isEqualTo("WAIT_PAY");
        assertThat(count("seckill_recovery_task")).isEqualTo(1);
        byte[] good=new ObjectMapper().writeValueAsBytes(Map.of("eventId",fact.callbackEventId(),"merchantPaymentNo",fact.merchantPaymentNo(),
            "providerTradeNo",fact.providerTradeNo(),"amount","99.00","currency","CNY",
            "status","SUCCESS","paidAt",SeckillV2Clock.toInstant(fact.paidAt()).toEpochMilli()));
        String goodSig=signature.sign(second,nonce,"POST",path,good);
        assertThat(callback.notify("mock-v1",Long.toString(second),nonce,goodSig,good)).isEqualTo("PAID");
        assertThat(callback.notify("mock-v1",Long.toString(second),nonce,goodSig,good)).isEqualTo("PAID");
        assertThat(count("seckill_mail_task")).isEqualTo(1);
    }
    @Test void pendingProviderNotificationRecoversPaidOrderWithoutCashierRetry() {
        paid();var signer=new PaymentCallbackSignature("custom-key","test-secret",Clock.systemUTC());
        assertThat(jdbc.queryForObject("select next_notify_at from mock_payment_v2",LocalDateTime.class))
            .isBeforeOrEqualTo(LocalDateTime.now(ZoneOffset.UTC));
        var callback=new SeckillV2CallbackService(new ObjectMapper(),signer,provider,payments);
        var notifications=new MockPaymentNotificationService(jdbc,new ObjectMapper(),new SeckillV2Clock(Clock.systemUTC()),signer,callback);
        notifications.deliverDue(10);notifications.deliverDue(10);
        assertThat(state("mock_payment_v2","notify_state")).isEqualTo("ACKED");
        assertThat(state("seckill_order_v2","status")).isEqualTo("PAID");
        assertThat(count("seckill_mail_task")).isEqualTo(1);
    }
    @Test void paidCallbackAfterReleaseQueuesOneRefundAndLeavesNewOwnerUntouched() {
        var fact=paid();
        jdbc.update("update seckill_order_v2 set status='CLOSED',closed_at=current_timestamp where id=10");
        jdbc.update("update seckill_reservation_v2 set state='RELEASED' where order_id=10");
        jdbc.update("update seckill_stock_v2 set locked_stock=0,available_stock=1 where activity_id=1");
        jdbc.update("update seckill_qualification_v2 set owner_request_id='new-request',order_id=11 where activity_id=1");
        assertThat(payments.confirmTrusted(fact)).isEqualTo("CLOSED");
        assertThat(payments.confirmTrusted(fact)).isEqualTo("CLOSED");
        assertThat(count("seckill_refund_v2")).isEqualTo(1);
        assertThat(count("seckill_mail_task")).isZero();
        assertThat(state("seckill_qualification_v2","owner_request_id")).isEqualTo("new-request");
        var refund=new SeckillV2RefundService(jdbc,new SeckillV2Clock(Clock.systemUTC()),provider);
        refund.refundDue(10);refund.refundDue(10);
        assertThat(state("seckill_refund_v2","status")).isEqualTo("SUCCESS");
        assertThat(count("mock_refund_v2")).isEqualTo(1);
    }
    @Test @EnabledIfSystemProperty(named="seckillV2.mysql",matches="true")
    void concurrentProviderPayAndUserCancelCannotBothConfirmAndRelease() throws Exception {
        provider.createOrGet(new MockPaymentService.CreateCommand("SKPAY10",10,1,new BigDecimal("99.00"),"CNY",now.plusSeconds(900)));
        var tx=new DataSourceTransactionManager(jdbc.getDataSource());var clock=new SeckillV2Clock(Clock.systemUTC());
        var ids=new SeckillV2IdAllocator(jdbc,tx);
        var close=new SeckillV2CloseService(jdbc,tx,clock,ids,provider,payments);
        var gate=new java.util.concurrent.CountDownLatch(1);
        try(var executor=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var paying=executor.submit(() -> {gate.await();try{payments.confirmTrusted(provider.confirm(1,"SKPAY10","00000000-0000-0000-0000-000000000011"));}catch(IllegalStateException expected){}return null;});
            var closing=executor.submit(() -> {gate.await();close.cancel(1,10);return null;});
            gate.countDown();paying.get(15,java.util.concurrent.TimeUnit.SECONDS);closing.get(15,java.util.concurrent.TimeUnit.SECONDS);
        }
        String order=state("seckill_order_v2","status");
        assertThat(order).isIn("PAID","CLOSED");
        assertThat(state("seckill_reservation_v2","state")).isEqualTo("PAID".equals(order)?"CONFIRMED":"RELEASED");
        assertThat(jdbc.queryForObject("select available_stock+locked_stock+sold_stock from seckill_stock_v2",Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select locked_stock from seckill_stock_v2",Integer.class)).isZero();
        assertThat(count("seckill_mail_task")).isEqualTo("PAID".equals(order)?1:0);
    }
}
