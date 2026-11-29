package com.hm.badminton.seckill.v2;

import com.hm.badminton.seckill.v2.mapper.*;
import com.hm.badminton.seckill.v2.mq.*;
import com.hm.badminton.seckill.v2.redis.SeckillV2RedisGateway;
import com.hm.badminton.seckill.v2.service.*;
import com.hm.badminton.seckill.v2.support.SeckillV2Clock;
import java.time.*;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfSystemProperty(named="seckillV2.redis",matches="true")
class SeckillV2RecoveryTest {
    static final Instant NOW=Instant.parse("2026-10-13T03:00:00Z");
    AnnotationConfigApplicationContext context; JdbcTemplate jdbc;
    LettuceConnectionFactory factory;StringRedisTemplate redis;SeckillV2RedisGateway gateway;
    @BeforeEach void setup() {
        context=new AnnotationConfigApplicationContext(SeckillV2QuotaTest.Config.class,SeckillV2CreateTest.Config.class);
        jdbc=context.getBean(JdbcTemplate.class);
        jdbc.execute("alter table seckill_equipment add column seckill_price decimal(10,2)");
        jdbc.execute("create table equipment(id bigint primary key,name varchar(64),cover_url varchar(64))");
        jdbc.update("insert into equipment values(5,'racket','cover')");
        jdbc.update("insert into seckill_equipment(id,equipment_id,stock,status,start_at,end_at,flow_version,seckill_price) values(1,5,99,1,'2026-10-13 10:00:00','2026-10-13 12:00:00',2,99.00)");
        jdbc.update("insert into seckill_stock_v2(type,activity_id,product_id,total_stock,available_stock,status,created_at,updated_at) values(2,1,5,2,2,'OPEN',?,?)",LocalDateTime.ofInstant(NOW,ZoneOffset.UTC),LocalDateTime.ofInstant(NOW,ZoneOffset.UTC));
        factory=new LettuceConnectionFactory("127.0.0.1",26379);factory.afterPropertiesSet();factory.start();
        redis=new StringRedisTemplate(factory);gateway=new SeckillV2RedisGateway(redis,new com.fasterxml.jackson.databind.ObjectMapper());
        gateway.prepare(2,1,1,2,5,null,"99.00",NOW.minusSeconds(60).toEpochMilli(),NOW.plusSeconds(60).toEpochMilli());
    }
    @AfterEach void cleanup(){for(long id:new long[]{1,2})redis.delete(redis.keys(SeckillV2RedisGateway.prefix(2,id)+"*"));factory.destroy();context.close();}
    @AfterAll static void mysqlCleanup(){SeckillV2SchemaTest.cleanupMysql();}
    @Test void expiredUndecidedReceiptCreatesMysqlTombstoneBeforeRedisRelease() {
        var message=new CreateOrderMessage(UUID.randomUUID().toString(),"4000000000000000001","7",2,"1","5",null,1,
            "99.00","CNY",NOW.toEpochMilli(),NOW.plusSeconds(30).toEpochMilli(),1,"a".repeat(64));
        assertThat(gateway.reserve(message).code()).isEqualTo("ACCEPTED");
        var recovery=new SeckillV2RecoveryService(gateway,mock(SeckillV2AdmissionService.class),
            context.getBean(SeckillV2OrderService.class),context.getBean(SeckillStockMapper.class),
            context.getBean(SeckillRequestMapper.class),mock(SeckillV2MessageQuarantine.class),
            new SeckillV2Clock(Clock.fixed(NOW.plusSeconds(31),ZoneOffset.UTC)));
        recovery.retryPartition(2,1,1,10);
        assertThat(jdbc.queryForObject("select status from seckill_request_v2 where request_id=?",String.class,message.requestId())).isEqualTo("CLOSED");
        assertThat(jdbc.queryForObject("select count(*) from seckill_order_v2",Integer.class)).isZero();
        assertThat(redis.opsForValue().get(SeckillV2RedisGateway.prefix(2,1)+":e:1:stock")).isEqualTo("2");
        assertThat(context.getBean(SeckillV2OrderService.class).createPendingOrder(message).outcome()).isEqualTo("REJECTED");
        org.springframework.test.util.ReflectionTestUtils.setField(recovery,"transactions",context.getBean(org.springframework.transaction.PlatformTransactionManager.class));
        recovery.syncRedis();
        assertThat(jdbc.queryForObject("select redis_sync_state from seckill_request_v2 where request_id=?",String.class,message.requestId())).isEqualTo("DONE");
    }
    @Test void scheduledBatchOneAdvancesPartitionsAndBoundsRedisIntentSync() {
        jdbc.update("insert into seckill_stock_v2(type,activity_id,product_id,total_stock,available_stock,status,created_at,updated_at) values(2,2,5,2,2,'OPEN',?,?)",LocalDateTime.ofInstant(NOW,ZoneOffset.UTC),LocalDateTime.ofInstant(NOW,ZoneOffset.UTC));
        gateway.prepare(2,2,1,2,5,null,"99.00",NOW.minusSeconds(60).toEpochMilli(),NOW.plusSeconds(60).toEpochMilli());
        for(int id:new int[]{1,2}) {
            var message=new CreateOrderMessage(UUID.randomUUID().toString(),Long.toString(4000000000000000000L+id),Integer.toString(id+7),2,Integer.toString(id),"5",null,1,"99.00","CNY",NOW.toEpochMilli(),NOW.plusSeconds(30).toEpochMilli(),1,"a".repeat(64));
            assertThat(gateway.reserve(message).code()).isEqualTo("ACCEPTED");
        }
        var recovery=new SeckillV2RecoveryService(gateway,mock(SeckillV2AdmissionService.class),context.getBean(SeckillV2OrderService.class),context.getBean(SeckillStockMapper.class),context.getBean(SeckillRequestMapper.class),mock(SeckillV2MessageQuarantine.class),new SeckillV2Clock(Clock.fixed(NOW.plusSeconds(31),ZoneOffset.UTC)));
        var properties=new com.hm.badminton.config.SeckillV2Properties();properties.setBatchSize(1);
        org.springframework.test.util.ReflectionTestUtils.setField(recovery,"transactions",context.getBean(org.springframework.transaction.PlatformTransactionManager.class));
        org.springframework.test.util.ReflectionTestUtils.setField(recovery,"properties",properties);
        recovery.retryAdmission();assertThat(jdbc.queryForObject("select count(*) from seckill_request_v2",Integer.class)).isEqualTo(1);
        recovery.retryAdmission();assertThat(jdbc.queryForObject("select count(*) from seckill_request_v2",Integer.class)).isEqualTo(2);
        recovery.syncRedis();assertThat(jdbc.queryForObject("select count(*) from seckill_request_v2 where redis_sync_state='DONE'",Integer.class)).isEqualTo(1);
        recovery.syncRedis();assertThat(jdbc.queryForObject("select count(*) from seckill_request_v2 where redis_sync_state='DONE'",Integer.class)).isEqualTo(2);
    }
    @Test void quarantinedIdentityConflictsDoNotStarveBoundedRecoveryPage() {
        jdbc.update("update seckill_stock_v2 set total_stock=3,available_stock=3 where type=2 and activity_id=1");
        redis.opsForValue().set(SeckillV2RedisGateway.prefix(2,1)+":e:1:stock","3");
        var orders=context.getBean(SeckillV2OrderService.class);
        CreateOrderMessage[] receipts=new CreateOrderMessage[3];
        for(int i=0;i<3;i++) {
            receipts[i]=new CreateOrderMessage(String.format("00000000-0000-0000-0000-%012d",i+1),
                Long.toString(4000000000000000001L+i),Integer.toString(7+i),2,"1","5",null,1,
                "99.00","CNY",NOW.toEpochMilli(),NOW.plusSeconds(30).toEpochMilli(),1,"a".repeat(64));
            assertThat(gateway.reserve(receipts[i]).code()).isEqualTo("ACCEPTED");
        }
        for(int i=0;i<2;i++) {
            var foreign=new CreateOrderMessage(receipts[i].requestId(),receipts[i].orderId(),Integer.toString(70+i),
                2,"1","5",null,1,"99.00","CNY",NOW.toEpochMilli(),NOW.plusSeconds(30).toEpochMilli(),1,"a".repeat(64));
            assertThat(orders.abortRequest(foreign,"QUEUE_TIMEOUT").outcome()).isEqualTo("REJECTED");
            assertThat(gateway.claim(receipts[i],"old-lease-"+i,NOW.plusSeconds(1).toEpochMilli(),NOW.plusSeconds(60).toEpochMilli())).isTrue();
        }
        var recovery=new SeckillV2RecoveryService(gateway,mock(SeckillV2AdmissionService.class),orders,
            context.getBean(SeckillStockMapper.class),context.getBean(SeckillRequestMapper.class),
            new SeckillV2MessageQuarantine(jdbc,new com.hm.badminton.seckill.v2.support.SeckillV2IdAllocator(
                jdbc,context.getBean(org.springframework.jdbc.datasource.DataSourceTransactionManager.class))),
            new SeckillV2Clock(Clock.fixed(NOW.plusSeconds(31),ZoneOffset.UTC)));
        recovery.retryPartition(2,1,1,2);
        for(int i=0;i<2;i++)
            assertThat(gateway.published(receipts[i],"old-lease-"+i,NOW.plusSeconds(2).toEpochMilli(),false)).isEqualTo("STALE");
        recovery.retryPartition(2,1,1,2);
        assertThat(jdbc.queryForObject("select status from seckill_request_v2 where request_id=?",String.class,receipts[2].requestId())).isEqualTo("CLOSED");
        assertThat(jdbc.queryForObject("select count(*) from seckill_recovery_task where status='MANUAL'",Integer.class)).isEqualTo(2);
        for(int i=0;i<2;i++) {
            assertThat(gateway.read(2,1,1,receipts[i].requestId())).isNotNull();
            assertThat(redis.opsForHash().get(SeckillV2RedisGateway.prefix(2,1)+":e:1:owners",receipts[i].userId()))
                .isEqualTo(receipts[i].requestId()+":HELD");
            assertThat(redis.opsForZSet().score(SeckillV2RedisGateway.prefix(2,1)+":e:1:dispatch",receipts[i].requestId())).isNull();
            assertThat(redis.opsForZSet().score(SeckillV2RedisGateway.prefix(2,1)+":e:1:pending",receipts[i].requestId())).isNull();
        }
        assertThat(redis.opsForValue().get(SeckillV2RedisGateway.prefix(2,1)+":e:1:stock")).isEqualTo("1");
    }
}
