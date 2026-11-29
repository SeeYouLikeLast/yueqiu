package com.hm.badminton.seckill.v2;

import com.hm.badminton.seckill.v2.mapper.*;
import com.hm.badminton.seckill.v2.mq.CreateOrderMessage;
import com.hm.badminton.seckill.v2.service.SeckillV2OrderService;
import com.hm.badminton.seckill.v2.support.SeckillV2Clock;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.mybatis.spring.SqlSessionTemplate;
import java.time.*;
import static org.assertj.core.api.Assertions.*;

class SeckillV2CreateTest {
    static volatile java.util.concurrent.CountDownLatch qualificationInsertEntered;
    AnnotationConfigApplicationContext context; JdbcTemplate jdbc; SeckillV2OrderService service;
    static final Instant NOW=Instant.parse("2026-10-13T03:00:00Z");
    @BeforeEach void setup() {
        context=new AnnotationConfigApplicationContext(SeckillV2QuotaTest.Config.class,Config.class);
        jdbc=context.getBean(JdbcTemplate.class); service=context.getBean(SeckillV2OrderService.class);
        jdbc.execute("alter table seckill_equipment add column seckill_price decimal(10,2)");
        jdbc.execute("create table equipment(id bigint primary key,name varchar(64),cover_url varchar(64))");
        jdbc.update("insert into equipment values(5,'racket','cover')");
        jdbc.update("insert into seckill_equipment(id,equipment_id,stock,status,start_at,end_at,flow_version,seckill_price) values(1,5,99,1,'2026-10-13 10:00:00','2026-10-13 12:00:00',2,99.00)");
        jdbc.update("insert into seckill_stock_v2(type,activity_id,product_id,total_stock,available_stock,status,created_at,updated_at) values(2,1,5,2,2,'OPEN',?,?)",LocalDateTime.ofInstant(NOW,ZoneOffset.UTC),LocalDateTime.ofInstant(NOW,ZoneOffset.UTC));
    }
    @AfterEach void cleanup() { qualificationInsertEntered=null; context.close(); }
    @AfterAll static void mysqlCleanup() { SeckillV2SchemaTest.cleanupMysql(); }
    CreateOrderMessage message(long order,long user,long epoch,long expire) {
        return new CreateOrderMessage(java.util.UUID.randomUUID().toString(),Long.toString(order),Long.toString(user),2,"1","5",null,1,"99.00","CNY",NOW.toEpochMilli()-1000,expire,epoch,"a".repeat(64));
    }
    int number(String sql) {return jdbc.queryForObject(sql,Integer.class);}
    @Test void duplicateDeliveryCreatesSinglePendingOrderWithoutTouchingOrdinaryInventory() {
        var m=message(4000000000000000001L,7,1,NOW.toEpochMilli()+29000);
        assertThat(service.createPendingOrder(m).outcome()).isEqualTo("CREATED");
        assertThat(service.createPendingOrder(m).outcome()).isEqualTo("EXISTING");
        assertThat(number("select count(*) from seckill_order_v2")).isEqualTo(1);
        assertThat(number("select available_stock from seckill_stock_v2")).isEqualTo(1);
        assertThat(number("select locked_stock from seckill_stock_v2")).isEqualTo(1);
        assertThat(number("select stock from seckill_equipment where id=1")).isEqualTo(99);
        var order=context.getBean(SeckillOrderV2Mapper.class).selectByRequestId(m.requestId());
        assertThat(order.getPayExpireAt()).isEqualTo(LocalDateTime.ofInstant(NOW.plusSeconds(900),ZoneOffset.UTC));
        assertThat(order.getCloseCheckAt()).isBetween(order.getPayExpireAt(),order.getPayExpireAt().plusSeconds(30));
        assertThat(order.getTimeoutPublishState().name()).isEqualTo("PENDING");
        assertThat(snapshot(m).path("coverUrl").asText()).isEqualTo("cover");
    }
    com.fasterxml.jackson.databind.JsonNode snapshot(CreateOrderMessage m) {
        try{var json=new com.fasterxml.jackson.databind.ObjectMapper();var node=json.readTree(context.getBean(SeckillOrderV2Mapper.class).selectByRequestId(m.requestId()).getProductSnapshot());
            // H2 JSON stores a bound VARCHAR as a JSON string; MySQL stores the JSON object.
            return node.isTextual()?json.readTree(node.asText()):node;}
        catch(Exception e){throw new AssertionError(e);}
    }
    CreateOrderMessage venueMessage() {
        jdbc.execute("create table venue(id bigint primary key,title varchar(64),cover_url varchar(64))");
        jdbc.execute("create table venue_inventory(id bigint primary key,service_date date,start_time time,end_time time)");
        jdbc.execute("alter table seckill_venue add column seckill_price decimal(10,2)");
        jdbc.update("insert into venue values(6,'Court A','venue-cover')");
        jdbc.update("insert into venue_inventory values(100,'2026-10-14','09:00:00','10:00:00')");
        jdbc.update("insert into seckill_venue(id,venue_id,inventory_id,stock,status,start_at,end_at,flow_version,seckill_price) values(2,6,100,9,1,'2026-10-13 10:00:00','2026-10-13 12:00:00',2,88.00)");
        jdbc.update("insert into seckill_stock_v2(type,activity_id,product_id,inventory_id,total_stock,available_stock,status,created_at,updated_at) values(1,2,6,100,2,2,'OPEN',?,?)",LocalDateTime.ofInstant(NOW,ZoneOffset.UTC),LocalDateTime.ofInstant(NOW,ZoneOffset.UTC));
        return new CreateOrderMessage(java.util.UUID.randomUUID().toString(),"4000000000000000002","8",1,"2","6","100",1,"88.00","CNY",NOW.toEpochMilli()-1000,NOW.toEpochMilli()+29000,1,"b".repeat(64));
    }
    @Test void venueSnapshotSurvivesMutableCatalogAndInventoryEditsAndReplay() {
        var m=venueMessage(); assertThat(service.createPendingOrder(m).outcome()).isEqualTo("CREATED");
        jdbc.update("update venue set title='Renamed',cover_url=null");
        jdbc.update("update venue_inventory set service_date='2026-11-01',start_time='13:00:00',end_time='14:00:00'");
        assertThat(service.createPendingOrder(m).outcome()).isEqualTo("EXISTING");
        var frozen=snapshot(m);
        assertThat(frozen.path("productName").asText()).isEqualTo("Court A");
        assertThat(frozen.path("coverUrl").asText()).isEqualTo("venue-cover");
        assertThat(frozen.path("serviceDate").asText()).isEqualTo("2026-10-14");
        assertThat(frozen.path("startTime").asText()).isEqualTo("09:00");
        assertThat(frozen.path("endTime").asText()).isEqualTo("10:00");
    }
    @Test void venueMissingSessionIsRejectedAndEquipmentNullableCoverIsFrozenSafely() {
        var m=venueMessage();jdbc.update("update venue_inventory set end_time=null");
        assertThat(service.createPendingOrder(m).reasonCode()).isEqualTo("ACTIVITY_UNAVAILABLE");
        jdbc.update("update equipment set cover_url=null");
        var equipment=message(4000000000000000003L,9,1,NOW.toEpochMilli()+29000);
        assertThat(service.createPendingOrder(equipment).outcome()).isEqualTo("CREATED");
        assertThat(snapshot(equipment).has("coverUrl")).isTrue();
        assertThat(snapshot(equipment).path("coverUrl").isNull()).isTrue();
    }
    @Test @EnabledIfSystemProperty(named="seckillV2.mysql",matches="true")
    void historicalVenueOrderViewUsesFrozenNameAfterCatalogEdit() {
        var m=venueMessage();service.createPendingOrder(m);jdbc.update("update venue set title='Renamed'");
        var query=new com.hm.badminton.seckill.v2.service.SeckillV2QueryService(
            context.getBean(SeckillActivityV2Mapper.class),context.getBean(SeckillStockMapper.class),
            context.getBean(SeckillRequestMapper.class),context.getBean(SeckillOrderV2Mapper.class),
            org.mockito.Mockito.mock(com.hm.badminton.seckill.v2.redis.SeckillV2RedisGateway.class),new SeckillV2Clock(Clock.fixed(NOW,ZoneOffset.UTC)));
        assertThat(query.order(8,Long.parseLong(m.orderId())).productName()).isEqualTo("Court A");
    }
    @Test void abortFirstCreatesTombstoneAndLateDeliveryNeverMovesStock() {
        var m=message(4000000000000000001L,7,1,NOW.toEpochMilli()+29000);
        service.abortRequest(m,"QUEUE_TIMEOUT");
        assertThat(service.createPendingOrder(m).outcome()).isEqualTo("REJECTED");
        assertThat(number("select count(*) from seckill_order_v2")).isZero();
        assertThat(number("select available_stock from seckill_stock_v2")).isEqualTo(2);
        assertThat(jdbc.queryForObject("select redis_action from seckill_request_v2",String.class)).isEqualTo("RELEASE");
    }
    @Test void createFirstPreventsAbortReleaseAndDifferentUserCannotReuseGlobalRequest() {
        var m=message(4000000000000000001L,7,1,NOW.toEpochMilli()+29000);
        service.createPendingOrder(m); assertThat(service.abortRequest(m,"QUEUE_TIMEOUT").outcome()).isEqualTo("EXISTING");
        var conflict=new CreateOrderMessage(m.requestId(),"4000000000000000002","8",2,"1","5",null,1,"99.00","CNY",m.admittedAt(),m.admissionExpireAt(),1,m.payloadHash());
        assertThatThrownBy(()->service.createPendingOrder(conflict)).isInstanceOf(SeckillV2OrderService.IdentityConflict.class);
        assertThat(jdbc.queryForObject("select redis_action from seckill_request_v2",String.class)).isEqualTo("NONE");
    }
    @Test void sameUserDifferentRequestsAndSoldOutAreDurableRejections() {
        service.createPendingOrder(message(4000000000000000001L,7,1,NOW.toEpochMilli()+29000));
        assertThat(service.createPendingOrder(message(4000000000000000002L,7,1,NOW.toEpochMilli()+29000)).reasonCode()).isEqualTo("EXISTING_OWNER");
        service.createPendingOrder(message(4000000000000000003L,8,1,NOW.toEpochMilli()+29000));
        assertThat(service.createPendingOrder(message(4000000000000000004L,9,1,NOW.toEpochMilli()+29000)).reasonCode()).isEqualTo("SOLD_OUT");
        assertThat(number("select count(*) from seckill_order_v2")).isEqualTo(2);
        assertThat(number("select available_stock+locked_stock+sold_stock from seckill_stock_v2")).isEqualTo(2);
    }
    @Test void oldEpochAloneDoesNotRejectValidMessageAndExpiredRequestCannotCreate() {
        jdbc.update("update seckill_stock_v2 set cache_epoch=2");
        assertThat(service.createPendingOrder(message(4000000000000000001L,7,1,NOW.toEpochMilli()+29000)).outcome()).isEqualTo("CREATED");
        assertThat(service.createPendingOrder(message(4000000000000000002L,8,1,NOW.toEpochMilli())).reasonCode()).isEqualTo("QUEUE_TIMEOUT");
    }
    @Test void concurrentAbortAndCreateSerializeOnOnePersistentDecision() throws Exception {
        var m=message(4000000000000000001L,7,1,NOW.toEpochMilli()+29000);
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->service.createPendingOrder(m)); var b=pool.submit(()->service.abortRequest(m,"QUEUE_TIMEOUT"));
            a.get(); b.get();
        }
        int orders=number("select count(*) from seckill_order_v2");
        assertThat(number("select available_stock from seckill_stock_v2")).isEqualTo(2-orders);
        assertThat(number("select locked_stock from seckill_stock_v2")).isEqualTo(orders);
        assertThat(jdbc.queryForObject("select status from seckill_request_v2",String.class)).isEqualTo(orders==1?"ORDER_CREATED":"CLOSED");
    }
    @Test void anotherUserCannotReadRequestOrOrderAndOwnerSeesOnlyCommittedOrder() {
        var m=message(4000000000000000001L,7,1,NOW.toEpochMilli()+29000);
        var query=new com.hm.badminton.seckill.v2.service.SeckillV2QueryService(
            context.getBean(SeckillActivityV2Mapper.class),context.getBean(SeckillStockMapper.class),
            context.getBean(SeckillRequestMapper.class),context.getBean(SeckillOrderV2Mapper.class),
            org.mockito.Mockito.mock(com.hm.badminton.seckill.v2.redis.SeckillV2RedisGateway.class),
            new SeckillV2Clock(Clock.fixed(NOW,ZoneOffset.UTC)));
        service.createPendingOrder(m);
        assertThat(query.request(7,2,1,m.requestId()).orderId()).isEqualTo(m.orderId());
        assertThat(query.order(7,Long.parseLong(m.orderId())).orderId()).isEqualTo(m.orderId());
        assertThatThrownBy(()->query.request(8,2,1,m.requestId())).isInstanceOf(com.hm.badminton.common.BusinessException.class)
            .extracting("code").isEqualTo(404);
        assertThatThrownBy(()->query.order(8,Long.parseLong(m.orderId()))).isInstanceOf(com.hm.badminton.common.BusinessException.class)
            .extracting("code").isEqualTo(404);
    }
    @Test @EnabledIfSystemProperty(named="seckillV2.mysql",matches="true")
    void blockedQualificationDoesNotHoldStockLockBeforeQualificationLock() throws Exception {
        jdbc.update("insert into seckill_qualification_v2(type,activity_id,user_id,status,created_at,updated_at) values(2,1,7,'FREE',?,?)",
            LocalDateTime.ofInstant(NOW,ZoneOffset.UTC),LocalDateTime.ofInstant(NOW,ZoneOffset.UTC));
        var held=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        qualificationInsertEntered=new java.util.concurrent.CountDownLatch(1);
        var transaction=new org.springframework.transaction.support.TransactionTemplate(
            context.getBean(org.springframework.jdbc.datasource.DataSourceTransactionManager.class));
        var message=message(4000000000000000001L,7,1,NOW.toEpochMilli()+29000);
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var holder=pool.submit(()->transaction.execute(status->{
                jdbc.queryForObject("select status from seckill_qualification_v2 where type=2 and activity_id=1 and user_id=7 for update",String.class);
                held.countDown();
                try {if(!release.await(10,java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("holder timeout");}
                catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException(e);}
                return null;
            }));
            assertThat(held.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var creator=pool.submit(()->service.createPendingOrder(message));
            try {
                assertThat(qualificationInsertEntered.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                transaction.execute(status->{
                    assertThat(jdbc.queryForObject("select available_stock from seckill_stock_v2 where type=2 and activity_id=1 for update nowait",Integer.class)).isEqualTo(2);
                    return null;
                });
            } finally {release.countDown();}
            holder.get(10,java.util.concurrent.TimeUnit.SECONDS);
            assertThat(creator.get(10,java.util.concurrent.TimeUnit.SECONDS).outcome()).isEqualTo("CREATED");
        }
    }
    @Test void creationPublishesCommittedNotificationThroughInjectedHub() throws Exception {
        var hub=context.getBean(com.hm.badminton.seckill.v2.events.SeckillEventHub.class);
        var users=new com.hm.badminton.utils.UserContext();
        users.set(new com.hm.badminton.dto.LoginUser(7L,"","","",""));
        try {
            var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                new com.hm.badminton.seckill.v2.events.SeckillEventController(hub,users)).build();
            var response=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/seckill/v2/events")).andReturn().getResponse();
            var m=message(4000000000000000001L,7,1,NOW.toEpochMilli()+29000);
            assertThat(service.createPendingOrder(m).outcome()).isEqualTo("CREATED");
            long deadline=System.nanoTime()+2_000_000_000L;
            while(!response.getContentAsString().contains(m.requestId()) && System.nanoTime()<deadline)Thread.sleep(10);
            assertThat(response.getContentAsString()).contains("seckill.changed",m.requestId(),m.orderId());
            assertThat(number("select count(*) from seckill_order_v2 where status='WAIT_PAY'")).isEqualTo(1);
        } finally {users.clear();}
    }
    @Configuration static class Config {
        @Bean com.hm.badminton.seckill.v2.events.SeckillEventHub eventHub(){return new com.hm.badminton.seckill.v2.events.SeckillEventHub();}

        @Bean SeckillActivityV2Mapper activities(SqlSessionTemplate s) {return s.getMapper(SeckillActivityV2Mapper.class);}
        @Bean SeckillRequestMapper requests(SqlSessionTemplate s) {return s.getMapper(SeckillRequestMapper.class);}
        @Bean SeckillQualificationMapper qualifications(SqlSessionTemplate s) {
            var delegate=s.getMapper(SeckillQualificationMapper.class);
            return (SeckillQualificationMapper)java.lang.reflect.Proxy.newProxyInstance(
                SeckillQualificationMapper.class.getClassLoader(),new Class<?>[]{SeckillQualificationMapper.class},(proxy,method,args)->{
                    var entered=qualificationInsertEntered;
                    if(entered!=null && method.getName().equals("insertFreeIfAbsent")) entered.countDown();
                    try{return method.invoke(delegate,args);}
                    catch(java.lang.reflect.InvocationTargetException e){throw e.getCause();}
                });
        }
        @Bean SeckillOrderV2Mapper orders(SqlSessionTemplate s) {return s.getMapper(SeckillOrderV2Mapper.class);}
        @Bean SeckillReservationMapper reservations(SqlSessionTemplate s) {return s.getMapper(SeckillReservationMapper.class);}
        @Bean SeckillV2OrderService service(SeckillRequestMapper r,SeckillQualificationMapper q,SeckillStockMapper s,SeckillOrderV2Mapper o,SeckillReservationMapper v,SeckillActivityV2Mapper a) {
            return new SeckillV2OrderService(r,q,s,o,v,a,new SeckillV2Clock(Clock.fixed(NOW,ZoneOffset.UTC)),new com.hm.badminton.config.SeckillV2Properties());
        }
    }
}
