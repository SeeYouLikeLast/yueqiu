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
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import com.hm.badminton.config.SeckillV2Properties;
import static org.assertj.core.api.Assertions.*;

class SeckillV2TradePaymentTest {
    JdbcTemplate jdbc; MockPaymentService provider; SeckillV2PaymentService payments; SeckillV2RecoveryLedger recovery;
    final Instant now=Instant.now();
    @BeforeEach void setup() throws Exception {
        jdbc=SeckillV2SchemaTest.database(); var tx=new DataSourceTransactionManager(jdbc.getDataSource());
        var clock=new SeckillV2Clock(Clock.systemUTC());
        var ids=new SeckillV2IdAllocator(jdbc,tx);
        recovery=new SeckillV2RecoveryLedger(jdbc,tx,clock,ids,new SeckillV2Properties());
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
    @Test void reconcileDefinitiveProviderClosedDisablesCashierWithoutReleasingTradeResources() {
        var payment=payments.createPayment(1,10);
        provider.closeOrSeal("SKPAY10");
        var reconciled=payments.reconcile(1,Long.parseLong(payment.paymentId()));
        assertThat(reconciled.status()).isEqualTo("CLOSED");
        assertThat(reconciled.canConfirm()).isFalse();
        assertThat(state("seckill_order_v2","status")).isEqualTo("WAIT_PAY");
        assertThat(state("seckill_reservation_v2","state")).isEqualTo("HELD");
        jdbc.update("update seckill_payment_v2 set status='SUCCESS'");
        assertThat(payments.reconcile(1,Long.parseLong(payment.paymentId())).status()).isEqualTo("SUCCESS");
    }
    String state(String table,String column){return jdbc.queryForObject("select "+column+" from "+table,String.class);}
    <T> T batchOne(T service) {
        var properties=new SeckillV2Properties();properties.setBatchSize(1);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"properties",properties);return service;
    }
    @Test void scheduledPaymentRecoveryOnlyTouchesOneDuePaymentPerTick() {
        var clock=new SeckillV2Clock(Clock.systemUTC());var t=clock.utcNow();
        jdbc.update("insert into seckill_order_v2(id,request_id,order_no,type,activity_id,user_id,product_id,product_snapshot,quantity,amount,currency,status,pay_expire_at,close_check_at,timeout_event_id,created_at,updated_at) values(20,'request-20','SK20',2,1,2,5,'{}',1,99.00,'CNY','WAIT_PAY',?,?,'timeout:20',?,?)",t.plusMinutes(15),t.plusMinutes(15),t,t);
        for(long id:new long[]{10,20})jdbc.update("insert into seckill_payment_v2(id,order_id,merchant_payment_no,amount,currency,status,expire_at,created_at,updated_at) values(?,?,?,99.00,'CNY','CREATING',?,?,?)",id,id,"SKPAY"+id,t.plusMinutes(15),t,t);
        var service=batchOne(new SeckillV2PaymentRecoveryService(jdbc,clock,provider,payments,recovery));
        service.scheduled();
        assertThat(jdbc.queryForObject("select sum(reconcile_attempts) from seckill_payment_v2",Integer.class)).isEqualTo(1);
        service.scheduled();
        assertThat(jdbc.queryForObject("select sum(reconcile_attempts) from seckill_payment_v2",Integer.class)).isEqualTo(2);
    }
    void twoPaidProviderFacts() {
        paid();provider.createOrGet(new MockPaymentService.CreateCommand("SKPAY20",20,2,new BigDecimal("99.00"),"CNY",now.plusSeconds(900)));
        provider.confirm(2,"SKPAY20","00000000-0000-0000-0000-000000000020");
    }
    @Test void scheduledNotificationsOnlyAttemptOneDueFactPerTick() {
        twoPaidProviderFacts();var clock=new SeckillV2Clock(Clock.systemUTC());
        var signer=new PaymentCallbackSignature("mock-v1","test-secret",Clock.systemUTC());
        var callback=new SeckillV2CallbackService(new ObjectMapper(),signer,provider,payments);
        var service=batchOne(new MockPaymentNotificationService(jdbc,new ObjectMapper(),clock,signer,callback,recovery));
        service.scheduled();
        assertThat(jdbc.queryForObject("select sum(notify_attempts) from mock_payment_v2",Integer.class)).isEqualTo(1);
        service.scheduled();
        assertThat(jdbc.queryForObject("select sum(notify_attempts) from mock_payment_v2",Integer.class)).isEqualTo(2);
    }
    @Test void scheduledRefundsOnlySettleOneDueRefundPerTick() {
        twoPaidProviderFacts();var clock=new SeckillV2Clock(Clock.systemUTC());var t=clock.utcNow();
        for(long id:new long[]{10,20})jdbc.update("insert into seckill_refund_v2(id,refund_no,order_id,merchant_payment_no,provider_trade_no,amount,reason,status,created_at,updated_at) values(?,?,?,?,?,99.00,'LATE_PAYMENT','PENDING',?,?)",id,"SKREF"+id,id,"SKPAY"+id,provider.query("SKPAY"+id).providerTradeNo(),t,t);
        var service=batchOne(new SeckillV2RefundService(jdbc,clock,provider));service.scheduled();
        assertThat(jdbc.queryForObject("select count(*) from seckill_refund_v2 where status='SUCCESS'",Integer.class)).isEqualTo(1);
        service.scheduled();
        assertThat(jdbc.queryForObject("select count(*) from seckill_refund_v2 where status='SUCCESS'",Integer.class)).isEqualTo(2);
    }
    @Test void paidFactConfirmsAllResourcesAndCreatesOneMailSnapshot() {
        recovery.defer("timeout-publish:10","TIMEOUT","10","PUBLISH_PENDING","TIMEOUT_PUBLISH_FAILED",next->{});
        var fact=paid();
        assertThat(payments.confirmTrusted(fact)).isEqualTo("PAID");
        assertThat(payments.confirmTrusted(fact)).isEqualTo("PAID");
        assertThat(state("seckill_order_v2","status")).isEqualTo("PAID");
        assertThat(state("seckill_reservation_v2","state")).isEqualTo("CONFIRMED");
        assertThat(state("seckill_qualification_v2","status")).isEqualTo("PURCHASED");
        assertThat(state("seckill_payment_v2","status")).isEqualTo("SUCCESS");
        assertThat(jdbc.queryForObject("select status from seckill_recovery_task where task_key='timeout-publish:10'",String.class)).isEqualTo("DONE");
        assertThat(state("seckill_request_v2","redis_action")).isEqualTo("CONFIRM");
        assertThat(jdbc.queryForObject("select sold_stock from seckill_stock_v2",Integer.class)).isEqualTo(1);
        assertThat(count("seckill_mail_task")).isEqualTo(1);
        assertThat(state("seckill_mail_task","recipient")).isEqualTo("buyer@example.test");
        assertThat(state("seckill_mail_task","event_type")).isEqualTo("PAID_MAIL");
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
        new SeckillV2PaymentRecoveryService(jdbc,new SeckillV2Clock(Clock.systemUTC()),provider,payments,recovery).recoverDue(10);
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
        var notifications=new MockPaymentNotificationService(jdbc,new ObjectMapper(),new SeckillV2Clock(Clock.systemUTC()),signer,callback,recovery);
        notifications.deliverDue(10);notifications.deliverDue(10);
        assertThat(state("mock_payment_v2","notify_state")).isEqualTo("ACKED");
        assertThat(state("seckill_order_v2","status")).isEqualTo("PAID");
        assertThat(count("seckill_mail_task")).isEqualTo(1);
    }
    @Test void failedPaymentRecoveryPersistsSanitizedBackoffAndKeepsOrderHeld() {
        var t=LocalDateTime.now(ZoneOffset.UTC);
        jdbc.update("insert into seckill_payment_v2(id,order_id,merchant_payment_no,amount,currency,status,expire_at,created_at,updated_at) values(77,10,'SKPAY10',99.00,'CNY','CREATING',?,?,?)",t.plusMinutes(15),t,t);
        var tx=new DataSourceTransactionManager(jdbc.getDataSource());var clock=new SeckillV2Clock(Clock.systemUTC());
        var failing=new MockPaymentService(jdbc,tx,clock){@Override public Fact query(String no){throw new IllegalStateException("secret transport details");}};
        var service=new SeckillV2PaymentRecoveryService(jdbc,clock,failing,payments,recovery);
        service.recoverDue(10);
        assertThat(state("seckill_order_v2","status")).isEqualTo("WAIT_PAY");
        assertThat(state("seckill_reservation_v2","state")).isEqualTo("HELD");
        assertThat(jdbc.queryForObject("select attempts from seckill_recovery_task where task_key='payment-reconcile:77'",Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select last_error_code from seckill_recovery_task where task_key='payment-reconcile:77'",String.class)).isEqualTo("PAYMENT_PROVIDER_UNKNOWN");
        assertThat(jdbc.queryForObject("select audit_note from seckill_recovery_task where task_key='payment-reconcile:77'",String.class)).doesNotContain("secret transport details");
        var next=jdbc.queryForObject("select reconcile_next_at from seckill_payment_v2 where id=77",LocalDateTime.class);
        assertThat(next).isAfter(clock.utcNow()).isBefore(clock.utcNow().plusSeconds(3));
    }
    @Test void failedProviderNotificationPersistsSanitizedBackoffWithoutLosingPaidFact() {
        paid();jdbc.execute("alter table seckill_mail_task add constraint reject_mail check(order_id <> 10)");
        var clock=new SeckillV2Clock(Clock.systemUTC());var signer=new PaymentCallbackSignature("mock-v1","test-secret",Clock.systemUTC());
        var callback=new SeckillV2CallbackService(new ObjectMapper(),signer,provider,payments);
        new MockPaymentNotificationService(jdbc,new ObjectMapper(),clock,signer,callback,recovery).deliverDue(10);
        assertThat(state("mock_payment_v2","status")).isEqualTo("SUCCESS");
        assertThat(state("seckill_order_v2","status")).isEqualTo("WAIT_PAY");
        assertThat(jdbc.queryForObject("select attempts from seckill_recovery_task where task_key='payment-notify:SKPAY10'",Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select last_error_code from seckill_recovery_task where task_key='payment-notify:SKPAY10'",String.class)).isEqualTo("PAYMENT_NOTIFY_FAILED");
        assertThat(jdbc.queryForObject("select next_notify_at from mock_payment_v2 where merchant_payment_no='SKPAY10'",LocalDateTime.class))
            .isAfter(clock.utcNow());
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
    @Test void signedLateSuccessAfterActualCloseRecordsOneRefundWithoutRevivingResources() throws Exception {
        provider.createOrGet(new MockPaymentService.CreateCommand("SKPAY10",10,1,new BigDecimal("99.00"),"CNY",now.plusSeconds(900)));
        var tx=new DataSourceTransactionManager(jdbc.getDataSource());var clock=new SeckillV2Clock(Clock.systemUTC());
        var close=new SeckillV2CloseService(jdbc,tx,clock,new SeckillV2IdAllocator(jdbc,tx),provider,payments,
            new SeckillV2RecoveryLedger(jdbc,tx,clock,new SeckillV2IdAllocator(jdbc,tx),new SeckillV2Properties()));
        assertThat(close.cancel(1,10)).isEqualTo("CLOSED");
        assertThat(state("seckill_payment_v2","status")).isEqualTo("CLOSED");
        assertThat(state("seckill_reservation_v2","state")).isEqualTo("RELEASED");
        // 1、测试故障注入模拟渠道外部迟到的权威成功事实；正常 mock 状态机仍禁止 CLOSED→SUCCESS。
        var paidAt=LocalDateTime.now(ZoneOffset.UTC).withNano(0);
        jdbc.update("update mock_payment_v2 set status='SUCCESS',provider_trade_no='SKTRADELATE10',paid_at=?,callback_event_id='mock-paid:SKPAY10' where merchant_payment_no='SKPAY10'",paidAt);
        assertThat(provider.query("SKPAY10").paidAt()).isEqualTo(paidAt);
        jdbc.update("update seckill_qualification_v2 set status='HELD',owner_request_id='new-request',order_id=11 where activity_id=1");
        var signature=new PaymentCallbackSignature("mock-v1","test-secret",Clock.systemUTC());
        var callback=new SeckillV2CallbackService(new ObjectMapper(),signature,provider,payments);
        byte[] body=new ObjectMapper().writeValueAsBytes(Map.of("eventId","mock-paid:SKPAY10","merchantPaymentNo","SKPAY10",
            "providerTradeNo","SKTRADELATE10","amount","99.00","currency","CNY","status","SUCCESS",
            "paidAt",SeckillV2Clock.toInstant(paidAt).toEpochMilli()));
        long second=Instant.now().getEpochSecond();String nonce="00000000-0000-0000-0000-000000000012";
        String mac=signature.sign(second,nonce,"POST","/internal/seckill/v2/payment-notifications",body);
        assertThat(callback.notify("mock-v1",Long.toString(second),nonce,mac,body)).isEqualTo("CLOSED");
        assertThat(callback.notify("mock-v1",Long.toString(second),nonce,mac,body)).isEqualTo("CLOSED");
        assertThat(state("seckill_payment_v2","status")).isEqualTo("SUCCESS");
        assertThat(count("seckill_payment_v2")).isEqualTo(1);
        assertThat(count("seckill_refund_v2")).isEqualTo(1);
        assertThat(count("seckill_mail_task")).isZero();
        assertThat(state("seckill_qualification_v2","owner_request_id")).isEqualTo("new-request");
        assertThat(jdbc.queryForObject("select available_stock from seckill_stock_v2",Integer.class)).isEqualTo(1);
        new SeckillV2RefundService(jdbc,clock,provider).refundDue(10);
        new SeckillV2RefundService(jdbc,clock,provider).refundDue(10);
        assertThat(state("seckill_refund_v2","status")).isEqualTo("SUCCESS");
        assertThat(count("mock_refund_v2")).isEqualTo(1);
    }
    @Test void missingEmailSkipsMailWithoutRollingBackPaidOrder() {
        jdbc.update("update users set email=null where id=1");
        assertThat(payments.confirmTrusted(paid())).isEqualTo("PAID");
        assertThat(state("seckill_order_v2","status")).isEqualTo("PAID");
        assertThat(count("seckill_mail_task")).isEqualTo(1);
        assertThat(state("seckill_mail_task","delivery_state")).isEqualTo("SKIPPED");
        assertThat(state("seckill_mail_task","last_error_code")).isEqualTo("EMAIL_MISSING");
    }
    @Test void invalidEmailSkipsMailWithoutRollingBackPaidOrder() {
        jdbc.update("update users set email='not-an-address' where id=1");
        assertThat(payments.confirmTrusted(paid())).isEqualTo("PAID");
        assertThat(state("seckill_order_v2","status")).isEqualTo("PAID");
        assertThat(count("seckill_mail_task")).isEqualTo(1);
        assertThat(state("seckill_mail_task","delivery_state")).isEqualTo("SKIPPED");
        assertThat(state("seckill_mail_task","last_error_code")).isEqualTo("EMAIL_INVALID");
    }
    @Test @EnabledIfSystemProperty(named="seckillV2.redis",matches="true")
    void ownerReconcileIsAtomicallyLimitedPerUserAndGetStaysReadOnly() throws Exception {
        var payment=payments.createPayment(1,10);long id=Long.parseLong(payment.paymentId());
        var factory=new LettuceConnectionFactory("127.0.0.1",26379);factory.afterPropertiesSet();factory.start();
        var redis=new StringRedisTemplate(factory);String key="sk:v2:payment:reconcile:u:1";
        redis.delete(key);
        try {
            var settings=new SeckillV2Properties();settings.setReconcileCooldownSeconds(1);
            var reconcile=new SeckillV2ReconcileService(payments,redis,settings);
            assertThatThrownBy(()->reconcile.reconcile(2,id)).isInstanceOf(com.hm.badminton.common.BusinessException.class)
                .extracting("code").isEqualTo(404);
            assertThat(redis.hasKey(key)).isFalse();
            var gate=new java.util.concurrent.CountDownLatch(1);
            try(var executor=java.util.concurrent.Executors.newFixedThreadPool(8)) {
                var calls=new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
                for(int i=0;i<8;i++)calls.add(executor.submit(()->{gate.await();try{reconcile.reconcile(1,id);return 200;}
                    catch(com.hm.badminton.common.BusinessException e){return e.code();}}));
                gate.countDown();
                var outcomes=new java.util.ArrayList<Integer>();
                for(var call:calls)outcomes.add(call.get(10,java.util.concurrent.TimeUnit.SECONDS));
                assertThat(outcomes).filteredOn(x->x==200).hasSize(1);
                assertThat(outcomes).filteredOn(x->x==429).hasSize(7);
            }
            assertThat(payments.getPayment(1,id).paymentId()).isEqualTo(payment.paymentId());
            assertThatThrownBy(()->reconcile.reconcile(1,id)).isInstanceOf(com.hm.badminton.common.BusinessException.class)
                .extracting("code").isEqualTo(429);
            Thread.sleep(1100);
            assertThat(reconcile.reconcile(1,id).paymentId()).isEqualTo(payment.paymentId());
        } finally {redis.delete(key);factory.destroy();}
    }
    @Test @EnabledIfSystemProperty(named="seckillV2.redis",matches="true")
    void reconcileFailsClosedOnRedisOutageWithoutLeakingOwnerExistence() {
        var payment=payments.createPayment(1,10);long id=Long.parseLong(payment.paymentId());
        var factory=new LettuceConnectionFactory("127.0.0.1",1);factory.afterPropertiesSet();factory.start();
        try {
            var reconcile=new SeckillV2ReconcileService(payments,new StringRedisTemplate(factory),new SeckillV2Properties());
            assertThatThrownBy(()->reconcile.reconcile(2,id)).isInstanceOf(com.hm.badminton.common.BusinessException.class)
                .extracting("code").isEqualTo(404);
            assertThatThrownBy(()->reconcile.reconcile(1,id)).isInstanceOf(com.hm.badminton.common.BusinessException.class)
                .extracting("code").isEqualTo(503);
        } finally {factory.destroy();}
    }
    @Test @EnabledIfSystemProperty(named="seckillV2.mysql",matches="true")
    void concurrentProviderPayAndUserCancelCannotBothConfirmAndRelease() throws Exception {
        provider.createOrGet(new MockPaymentService.CreateCommand("SKPAY10",10,1,new BigDecimal("99.00"),"CNY",now.plusSeconds(900)));
        var tx=new DataSourceTransactionManager(jdbc.getDataSource());var clock=new SeckillV2Clock(Clock.systemUTC());
        var ids=new SeckillV2IdAllocator(jdbc,tx);
        var close=new SeckillV2CloseService(jdbc,tx,clock,ids,provider,payments,
            new SeckillV2RecoveryLedger(jdbc,tx,clock,ids,new SeckillV2Properties()));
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
