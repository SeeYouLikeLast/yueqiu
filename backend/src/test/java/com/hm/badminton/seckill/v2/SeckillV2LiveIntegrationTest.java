package com.hm.badminton.seckill.v2;

import com.fasterxml.jackson.databind.*;
import com.hm.badminton.seckill.v2.mq.*;
import com.hm.badminton.seckill.v2.payment.*;
import com.hm.badminton.seckill.v2.service.*;
import com.hm.badminton.seckill.v2.support.SeckillV2Clock;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.apache.rocketmq.spring.support.DefaultRocketMQListenerContainer;
import static org.assertj.core.api.Assertions.*;

/** Opt-in only: real MySQL, Redis, RocketMQ, HTTP and loopback SMTP; never public services. */
@EnabledIfSystemProperty(named="seckillV2.live",matches="true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SeckillV2LiveIntegrationTest {
    SeckillV2LiveFixture f;String base,owner,other;ObjectMapper json=new ObjectMapper();
    HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    @BeforeAll void start() throws Exception {
        f=new SeckillV2LiveFixture();var app=f.start(0);base="http://127.0.0.1:"+app.getWebServer().getPort();
        owner=f.token(91001);other=f.token(91002);
        System.out.println("LIVE_APP "+base+" schema="+f.schema+" smtp=127.0.0.1:"+f.smtp.port());
    }
    @AfterAll void stop() throws Exception {if(f!=null)f.close();}
    int count(String sql){return f.jdbc.queryForObject(sql,Integer.class);}
    String state(String table,String field,long order){return f.jdbc.queryForObject("select "+field+" from "+table+" where "+(table.equals("seckill_order_v2")?"id":"order_id")+"=?",String.class,order);}
    HttpResponse<String> request(String method,String path,String token,String body) throws Exception {
        var b=HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(15)).header("Content-Type","application/json");
        if(token!=null)b.header("Authorization","Bearer "+token);
        return http.send(b.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
    }
    JsonNode data(HttpResponse<String> response){assertThat(response.statusCode()).withFailMessage(response.body()).isBetween(200,202);try{return json.readTree(response.body()).path("data");}catch(Exception e){throw new AssertionError(e);}}
    static void await(String label,BooleanSupplier condition) throws Exception {long end=System.nanoTime()+Duration.ofSeconds(20).toNanos();while(System.nanoTime()<end){if(condition.getAsBoolean())return;Thread.sleep(50);}throw new AssertionError("timeout: "+label);}
    long order(long activity) throws Exception {
        String id=UUID.randomUUID().toString();
        JsonNode admitted=data(request("POST","/seckill/v2/2/"+activity+"/requests",owner,"{\"requestId\":\""+id+"\"}"));
        assertThat(admitted.path("requestId").asText()).isEqualTo(id);
        await("MQ1 order commit",()->count("select count(*) from seckill_order_v2 where request_id='"+id+"'")==1);
        long order=f.jdbc.queryForObject("select id from seckill_order_v2 where request_id=?",Long.class,id);
        var receipt=f.app.getBean(com.hm.badminton.seckill.v2.redis.SeckillV2RedisGateway.class).readExisting(2,activity,id);
        publishCreateAndAwaitAck(receipt.message());
        data(request("POST","/seckill/v2/2/"+activity+"/requests",owner,"{\"requestId\":\""+id+"\"}"));
        assertThat(count("select count(*) from seckill_order_v2 where request_id='"+id+"'")).isEqualTo(1);
        assertThat(count("select count(*) from seckill_qualification_v2 where activity_id="+activity)).isEqualTo(1);
        assertThat(count("select available_stock from seckill_stock_v2 where activity_id="+activity)).isEqualTo(3);
        assertThat(count("select locked_stock from seckill_stock_v2 where activity_id="+activity)).isEqualTo(1);
        assertThat(count("select total_stock-available_stock-locked_stock-sold_stock from seckill_stock_v2 where activity_id="+activity)).isZero();
        return order;
    }
    void publishCreateAndAwaitAck(CreateOrderMessage message) throws Exception {
        long before=f.deliveryEvidence.checkpoint();
        assertThat(f.app.getBean(SeckillV2CreatePublisher.class).send(message)).isEqualTo(SeckillV2CreatePublisher.State.ACK);
        String publication=f.deliveryEvidence.publicationAfter(before,message.eventId()).orElseThrow(()->new AssertionError("MQ1 publication hook missing"));
        // A later original ACK has the same event ID but a different client message ID and cannot satisfy this wait.
        await("new MQ1 publication consumed and ACKed",()->f.deliveryEvidence.acknowledgedAfter(before,message.eventId(),publication));
        System.out.println("LIVE_MQ1_ACK event="+message.eventId()+" message="+publication);
    }
    JsonNode payment(long order) throws Exception {return data(request("POST","/seckill/v2/orders/"+order+"/payments",owner,"{}"));}
    MockPaymentService.Fact pay(JsonNode payment) throws Exception {
        data(request("POST","/mock-payments/"+payment.path("merchantPaymentNo").asText()+"/confirm",owner,"{\"attemptId\":\""+UUID.randomUUID()+"\"}"));
        return f.app.getBean(MockPaymentService.class).query(payment.path("merchantPaymentNo").asText());
    }
    HttpResponse<String> callback(MockPaymentService.Fact fact,String amount,boolean valid) throws Exception {
        return callbackAt(fact,amount,valid,Instant.now().getEpochSecond());
    }
    HttpResponse<String> callbackAt(MockPaymentService.Fact fact,String amount,boolean valid,long seconds) throws Exception {
        String path="/internal/seckill/v2/payment-notifications";String nonce=UUID.randomUUID().toString();
        byte[] body=json.writeValueAsBytes(Map.of("eventId",fact.callbackEventId(),"merchantPaymentNo",fact.merchantPaymentNo(),"providerTradeNo",fact.providerTradeNo(),"amount",amount,"currency","CNY","status","SUCCESS","paidAt",SeckillV2Clock.toInstant(fact.paidAt()).toEpochMilli()));
        String signature=f.app.getBean(PaymentCallbackSignature.class).sign(seconds,nonce,"POST",path,body);
        var request=HttpRequest.newBuilder(URI.create(base+path)).header("Content-Type","application/json").header("X-Pay-Key-Id","mock-v1")
            .header("X-Pay-Timestamp",Long.toString(seconds)).header("X-Pay-Nonce",nonce).header("X-Pay-Signature",valid?signature:"0".repeat(64)).POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        return http.send(request,HttpResponse.BodyHandlers.ofString());
    }
    @Test @Order(1) void realSpringStartupAndConcurrentBroadcastTimerProbes() throws Exception {
        var containers=f.app.getBeansOfType(DefaultRocketMQListenerContainer.class).values();
        var mail=containers.stream().filter(c->c.getConsumerGroup().equals("hm-seckill-v2-mail-consumer")).findFirst().orElseThrow();
        assertThat(mail.getConsumer().getConsumeThreadMin()).isEqualTo(2);assertThat(mail.getConsumer().getConsumeThreadMax()).isEqualTo(2);
        for(var expected:Map.of("hm-seckill-v2-create-consumer",4,"hm-seckill-v2-timeout-consumer",2).entrySet()) {
            var container=containers.stream().filter(c->c.getConsumerGroup().equals(expected.getKey())).findFirst().orElseThrow();
            assertThat(container.getConsumer().getConsumeThreadMin()).isEqualTo(expected.getValue());
            assertThat(container.getConsumer().getConsumeThreadMax()).isEqualTo(expected.getValue());
        }
        var second=f.start(0);
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)){
            long start=System.nanoTime();var one=pool.submit(()->f.app.getBean(SeckillV2TimerProbe.class).run());var two=pool.submit(()->second.getBean(SeckillV2TimerProbe.class).run());
            one.get(12,java.util.concurrent.TimeUnit.SECONDS);two.get(12,java.util.concurrent.TimeUnit.SECONDS);
            System.out.println("LIVE_TWO_INSTANCE_PROBES elapsedMs="+(System.nanoTime()-start)/1_000_000);
        }finally{second.close();}
        assertThat(count("select count(*) from seckill_order_v2")).isZero();
    }
    @Test @Order(2) void httpAuthMq1PayWinsSignedCallbackAndMq3Smtp() throws Exception {
        long activity=f.activity(92001),order=order(activity);
        assertThat(request("GET","/seckill/v2/orders/"+order,null,null).statusCode()).isEqualTo(401);
        assertThat(request("GET","/seckill/v2/orders/"+order,other,null).statusCode()).isEqualTo(404);
        var view=data(request("GET","/seckill/v2/orders/"+order,owner,null));
        assertThat(view.path("orderId").isTextual()).isTrue();assertThat(view.path("amount").isTextual()).isTrue();
        var p=payment(order);var fact=pay(p);
        assertThat(request("GET","/seckill/v2/payments/"+p.path("paymentId").asText(),other,null).statusCode()).isEqualTo(404);
        assertThat(state("seckill_order_v2","status",order)).isEqualTo("WAIT_PAY");
        assertThat(callback(fact,"99.00",false).statusCode()).isEqualTo(401);
        assertThat(callbackAt(fact,"99.00",true,Instant.now().getEpochSecond()-301).statusCode()).isEqualTo(401);
        assertThat(callback(fact,"98.00",true).statusCode()).isEqualTo(500);
        // Provider success wins first; close must reconcile that fact rather than release resources.
        data(request("POST","/seckill/v2/orders/"+order+"/cancel",owner,"{}"));
        data(callback(fact,"99.00",true));data(callback(fact,"99.00",true));
        assertThat(state("seckill_order_v2","status",order)).isEqualTo("PAID");
        assertThat(state("seckill_reservation_v2","state",order)).isEqualTo("CONFIRMED");
        f.app.getBean(SeckillV2MailService.class).dispatchDue(100);
        await("MQ3 and SMTP SENT",()->state("seckill_mail_task","delivery_state",order).equals("SENT"));
        assertThat(state("seckill_mail_task","publish_state",order)).isEqualTo("PUBLISHED");
        assertThat(count("select count(*) from seckill_mail_task where order_id="+order)).isEqualTo(1);
        assertThat(f.smtp.accepted).hasSize(1);
        assertThat(count("select stock from equipment where id="+activity)).isEqualTo(6);
        assertThat(count("select sold_stock from seckill_stock_v2 where activity_id="+activity)).isEqualTo(1);
        assertThat(count("select total_stock-available_stock-locked_stock-sold_stock from seckill_stock_v2 where activity_id="+activity)).isZero();
    }
    @Test @Order(3) void closeWinsLateSuccessRefundKeepsNewRequestOwnerAndConservesRedis() throws Exception {
        long activity=f.activity(92002),closed=order(activity);var p=payment(closed);
        data(request("POST","/seckill/v2/orders/"+closed+"/cancel",owner,"{}"));
        assertThat(request("POST","/mock-payments/"+p.path("merchantPaymentNo").asText()+"/confirm",owner,"{\"attemptId\":\""+UUID.randomUUID()+"\"}").statusCode()).isEqualTo(409);
        assertThat(state("seckill_payment_v2","status",closed)).isEqualTo("CLOSED");
        f.app.getBean(SeckillV2RecoveryService.class).syncRedis();
        assertThat(f.app.getBean(org.springframework.data.redis.core.StringRedisTemplate.class).opsForValue().get("sk:v2:{2:"+activity+"}:e:1:stock")).isEqualTo("4");
        long replacement=order(activity);
        // Fault fixture only: the normal mock provider forbids CLOSED -> SUCCESS.
        f.jdbc.update("update mock_payment_v2 set status='SUCCESS',provider_trade_no=?,paid_at=UTC_TIMESTAMP(3),callback_event_id=? where merchant_payment_no=?",
            "SKTRADELATE"+closed,"mock-paid:SKPAY"+closed,"SKPAY"+closed);
        var fact=f.app.getBean(MockPaymentService.class).query("SKPAY"+closed);
        data(callback(fact,"99.00",true));data(callback(fact,"99.00",true));
        assertThat(state("seckill_order_v2","status",closed)).isEqualTo("CLOSED");
        assertThat(state("seckill_payment_v2","status",closed)).isEqualTo("SUCCESS");
        assertThat(state("seckill_reservation_v2","state",replacement)).isEqualTo("HELD");
        assertThat(f.jdbc.queryForObject("select order_id from seckill_qualification_v2 where activity_id=?",Long.class,activity)).isEqualTo(replacement);
        assertThat(count("select count(*) from seckill_mail_task where order_id="+closed)).isZero();
        f.app.getBean(SeckillV2RefundService.class).refundDue(100);f.app.getBean(SeckillV2RefundService.class).refundDue(100);
        assertThat(state("seckill_refund_v2","status",closed)).isEqualTo("SUCCESS");
        assertThat(count("select count(*) from mock_refund_v2 where merchant_payment_no='SKPAY"+closed+"'")).isEqualTo(1);
        assertThat(count("select available_stock from seckill_stock_v2 where activity_id="+activity)).isEqualTo(3);
        assertThat(count("select locked_stock from seckill_stock_v2 where activity_id="+activity)).isEqualTo(1);
    }
    @Test @Order(4) void failedHttpPayTransactionRollsBackEveryTradeWriteButProviderSuccessSurvives() throws Exception {
        long activity=f.activity(92003),order=order(activity);var fact=pay(payment(order));
        f.jdbc.execute("alter table seckill_mail_task add constraint live_reject_mail check(order_id<>"+order+")");
        try {
            assertThat(callback(fact,"99.00",true).statusCode()).isEqualTo(500);
            assertThat(state("seckill_order_v2","status",order)).isEqualTo("WAIT_PAY");
            assertThat(state("seckill_payment_v2","status",order)).isEqualTo("WAITING");
            assertThat(state("seckill_reservation_v2","state",order)).isEqualTo("HELD");
            assertThat(f.app.getBean(MockPaymentService.class).query(fact.merchantPaymentNo()).status()).isEqualTo("SUCCESS");
            assertThat(count("select count(*) from seckill_mail_task where order_id="+order)).isZero();
            assertThat(count("select locked_stock from seckill_stock_v2 where activity_id="+activity)).isEqualTo(1);
            assertThat(count("select sold_stock from seckill_stock_v2 where activity_id="+activity)).isZero();
            assertThat(f.jdbc.queryForObject("select status from seckill_qualification_v2 where activity_id=?",String.class,activity)).isEqualTo("HELD");
        }finally{f.jdbc.execute("alter table seckill_mail_task drop check live_reject_mail");}
        data(callback(fact,"99.00",true));
        sendMail(order,"SENT");
    }
    void sendMail(long order,String expected) throws Exception {
        f.app.getBean(SeckillV2MailService.class).dispatchDue(100);
        await("MQ3 delivery "+expected,()->state("seckill_mail_task","delivery_state",order).equals(expected));
    }
    long paidOrder(long activity) throws Exception {long order=order(f.activity(activity));data(callback(pay(payment(order)),"99.00",true));return order;}
    @Test @Order(5) void realSmtpTransientPermanentAmbiguousAndCrashedSendingHaveDistinctRecovery() throws Exception {
        long retry=paidOrder(92004);f.smtp.mode=LoopbackSmtpServer.Mode.REJECT_451;sendMail(retry,"RETRY");
        assertThat(state("seckill_order_v2","status",retry)).isEqualTo("PAID");
        assertThat(state("seckill_mail_task","last_error_code",retry)).isEqualTo("SMTP_4XX");
        f.jdbc.update("update seckill_mail_task set next_send_at=null,last_published_at=UTC_TIMESTAMP(3)-interval 61 second where order_id=?",retry);
        f.smtp.mode=LoopbackSmtpServer.Mode.ACCEPT;sendMail(retry,"SENT");
        long rejected=paidOrder(92005);f.smtp.mode=LoopbackSmtpServer.Mode.REJECT_550;sendMail(rejected,"FAILED");
        assertThat(state("seckill_mail_task","last_error_code",rejected)).isEqualTo("SMTP_ADDRESS_REJECTED");
        long ambiguous=paidOrder(92006);int before=f.smtp.accepted.size();
        f.smtp.mode=LoopbackSmtpServer.Mode.ACCEPT_THEN_DISCONNECT;sendMail(ambiguous,"UNKNOWN");
        assertThat(f.smtp.accepted).hasSize(before+1);
        assertThat(state("seckill_order_v2","status",ambiguous)).isEqualTo("PAID");
        duplicateMail(ambiguous);f.app.getBean(SeckillV2MailService.class).dispatchDue(100);
        assertThat(f.smtp.accepted).hasSize(before+1);
        long crashed=paidOrder(92007);
        f.jdbc.update("update seckill_mail_task set delivery_state='SENDING',send_attempts=1,send_lease_token=?,send_lease_until=UTC_TIMESTAMP(3)-interval 5 second where order_id=?",UUID.randomUUID().toString(),crashed);
        f.app.getBean(SeckillV2MailService.class).recoverDue(100);
        assertThat(state("seckill_mail_task","delivery_state",crashed)).isEqualTo("UNKNOWN");
        assertThat(state("seckill_mail_task","last_error_code",crashed)).isEqualTo("SEND_LEASE_EXPIRED");
        duplicateMail(crashed);assertThat(f.smtp.accepted).hasSize(before+1);
        f.smtp.mode=LoopbackSmtpServer.Mode.ACCEPT;
    }
    void duplicateMail(long order) throws Exception {
        long task=f.jdbc.queryForObject("select id from seckill_mail_task where order_id=?",Long.class,order);
        String event="paid-mail:"+order+":v1";long before=f.deliveryEvidence.checkpoint();
        assertThat(f.app.getBean(SeckillV2MailPublisher.class).send(new PaidMailMessage(Long.toString(task),Long.toString(order),System.currentTimeMillis()))).isEqualTo(SeckillV2MailPublisher.State.ACK);
        String publication=f.deliveryEvidence.publicationAfter(before,event).orElseThrow(()->new AssertionError("MQ3 publication client ID missing"));
        await("duplicate mail exact publication ACK without SMTP",()->f.deliveryEvidence.acknowledgedAfter(before,event,publication));
        System.out.println("LIVE_MQ3_ACK event="+event+" clientMessageId="+publication);
    }
    @Test @Order(6) void actualMq2AbsoluteDeliveryAndDatabaseFallbackKeepFixedPaymentDeadline() throws Exception {
        long activity=f.activity(92008),order=order(activity);
        var times=f.jdbc.queryForMap("select created_at,pay_expire_at,close_check_at from seckill_order_v2 where id=?",order);
        var created=(LocalDateTime)times.get("created_at");var original=(LocalDateTime)times.get("pay_expire_at");
        assertThat(Duration.between(created,original).toSeconds()).isEqualTo(900);
        assertThat((LocalDateTime)times.get("close_check_at")).isBetween(original,original.plusSeconds(30));
        // Test-only clock fixture compresses the wait; the production 15-minute configuration is unchanged.
        long expire=System.currentTimeMillis()+1500,due=expire+1500;
        f.jdbc.update("update seckill_order_v2 set pay_expire_at=?,close_check_at=? where id=?",SeckillV2Clock.toUtc(Instant.ofEpochMilli(expire)),SeckillV2Clock.toUtc(Instant.ofEpochMilli(due)),order);
        f.app.getBean(SeckillV2TimeoutService.class).dispatchDue(100);
        assertThat(state("seckill_order_v2","timeout_publish_state",order)).isEqualTo("PUBLISHED");
        assertThat(state("seckill_order_v2","status",order)).isEqualTo("WAIT_PAY");
        await("actual MQ2 close",()->state("seckill_order_v2","status",order).equals("CLOSED"));
        long closedAt=SeckillV2Clock.toInstant(f.jdbc.queryForObject("select closed_at from seckill_order_v2 where id=?",LocalDateTime.class,order)).toEpochMilli();
        assertThat(closedAt).isGreaterThanOrEqualTo(expire);
        System.out.println("LIVE_MQ2 dueDeltaMs="+(closedAt-due));
        long fallback=order(f.activity(92009));
        f.jdbc.update("update seckill_order_v2 set pay_expire_at=UTC_TIMESTAMP(3)-interval 10 second,close_check_at=UTC_TIMESTAMP(3)-interval 5 second where id=?",fallback);
        f.app.getBean(SeckillV2TimeoutService.class).reconcileExpired(100);
        assertThat(state("seckill_order_v2","status",fallback)).isEqualTo("CLOSED");
        assertThat(state("seckill_reservation_v2","state",fallback)).isEqualTo("RELEASED");
        assertThat(count("select timeout_publish_attempts from seckill_order_v2 where id="+fallback)).isZero();
    }
    @Test @Order(7) void providerUnknownRetainsResourcesUntilDatabaseFallbackConfirmsClose() throws Exception {
        long activity=f.activity(92010),order=order(activity);payment(order);
        f.jdbc.execute("alter table mock_payment_v2 add constraint live_reject_close check(merchant_payment_no<>'SKPAY"+order+"' or status<>'CLOSED')");
        try {
            data(request("POST","/seckill/v2/orders/"+order+"/cancel",owner,"{}"));
            assertThat(state("seckill_order_v2","status",order)).isEqualTo("CLOSING");
            assertThat(state("seckill_reservation_v2","state",order)).isEqualTo("HELD");
            assertThat(count("select locked_stock from seckill_stock_v2 where activity_id="+activity)).isEqualTo(1);
            assertThat(f.jdbc.queryForObject("select last_error_code from seckill_recovery_task where task_key=?",String.class,"timeout-close:"+order)).isEqualTo("PROVIDER_CLOSE_UNKNOWN");
        }finally{f.jdbc.execute("alter table mock_payment_v2 drop check live_reject_close");}
        f.jdbc.update("update seckill_order_v2 set close_next_retry_at=null where id=?",order);
        f.app.getBean(SeckillV2TimeoutService.class).reconcileExpired(100);
        assertThat(state("seckill_order_v2","status",order)).isEqualTo("CLOSED");
        assertThat(count("select available_stock from seckill_stock_v2 where activity_id="+activity)).isEqualTo(4);
    }
    @Test @Order(8) void oneHundredConcurrentHttpRetriesCreateOnlyOneOrderAndOneHeldStock() throws Exception {
        long activity=f.activity(92011);String id=UUID.randomUUID().toString();String body="{\"requestId\":\""+id+"\"}";
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(20)){
            var gate=new java.util.concurrent.CountDownLatch(1);var calls=new ArrayList<java.util.concurrent.Future<Integer>>();
            for(int i=0;i<100;i++)calls.add(pool.submit(()->{gate.await();return request("POST","/seckill/v2/2/"+activity+"/requests",owner,body).statusCode();}));
            gate.countDown();for(var call:calls)assertThat(call.get(20,java.util.concurrent.TimeUnit.SECONDS)).isBetween(200,202);
        }
        await("single order from 100 requests",()->count("select count(*) from seckill_order_v2 where activity_id="+activity)==1);
        assertThat(count("select locked_stock from seckill_stock_v2 where activity_id="+activity)).isEqualTo(1);
        assertThat(count("select available_stock from seckill_stock_v2 where activity_id="+activity)).isEqualTo(3);
        assertThat(count("select count(*) from seckill_qualification_v2 where activity_id="+activity)).isEqualTo(1);
    }
    CreateOrderMessage reserveMessage(long activity) {
        long candidate=f.app.getBean(com.hm.badminton.seckill.v2.support.SeckillV2IdAllocator.class).nextId();long now=System.currentTimeMillis();
        var message=new CreateOrderMessage(UUID.randomUUID().toString(),Long.toString(candidate),"91001",2,Long.toString(activity),Long.toString(activity),null,1,"99.00","CNY",now,now+30000,1,"a".repeat(64));
        assertThat(f.app.getBean(com.hm.badminton.seckill.v2.redis.SeckillV2RedisGateway.class).reserve(message).code()).isEqualTo("ACCEPTED");
        return message;
    }
    @Test @Order(9) void actualMq1CreateRollbackAndAbortTombstoneNeverLeakOrDoubleReserve() throws Exception {
        long activity=f.activity(92012);var message=reserveMessage(activity);
        f.jdbc.execute("alter table seckill_reservation_v2 add constraint live_reject_create check(order_id<>"+message.orderId()+")");
        try {
            assertThat(f.app.getBean(SeckillV2CreatePublisher.class).send(message)).isEqualTo(SeckillV2CreatePublisher.State.ACK);
            await("MQ1 T-create transaction failure",()->f.consumed.stream().anyMatch(c->c.eventId().equals(message.eventId())&&!c.success()));
            assertThat(count("select count(*) from seckill_order_v2 where activity_id="+activity)).isZero();
            assertThat(count("select count(*) from seckill_request_v2 where request_id='"+message.requestId()+"'")).isZero();
            assertThat(count("select count(*) from seckill_qualification_v2 where activity_id="+activity)).isZero();
            assertThat(count("select available_stock from seckill_stock_v2 where activity_id="+activity)).isEqualTo(4);
            assertThat(count("select locked_stock from seckill_stock_v2 where activity_id="+activity)).isZero();
        }finally{f.jdbc.execute("alter table seckill_reservation_v2 drop check live_reject_create");}
        publishCreateAndAwaitAck(message);
        assertThat(count("select count(*) from seckill_order_v2 where activity_id="+activity)).isEqualTo(1);
        assertThat(count("select count(*) from seckill_qualification_v2 where activity_id="+activity)).isEqualTo(1);
        assertThat(count("select available_stock from seckill_stock_v2 where activity_id="+activity)).isEqualTo(3);
        assertThat(count("select locked_stock from seckill_stock_v2 where activity_id="+activity)).isEqualTo(1);
        assertThat(count("select total_stock-available_stock-locked_stock-sold_stock from seckill_stock_v2 where activity_id="+activity)).isZero();
        long abortedActivity=f.activity(92013);var aborted=reserveMessage(abortedActivity);
        f.app.getBean(SeckillV2OrderService.class).abortRequest(aborted,"QUEUE_TIMEOUT");
        publishCreateAndAwaitAck(aborted);
        f.app.getBean(SeckillV2RecoveryService.class).syncRedis();
        assertThat(count("select count(*) from seckill_order_v2 where activity_id="+abortedActivity)).isZero();
        assertThat(count("select available_stock from seckill_stock_v2 where activity_id="+abortedActivity)).isEqualTo(4);
        assertThat(f.app.getBean(org.springframework.data.redis.core.StringRedisTemplate.class).opsForValue().get("sk:v2:{2:"+abortedActivity+"}:e:1:stock")).isEqualTo("4");
    }
}
