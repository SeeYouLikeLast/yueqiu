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
    @AfterEach void cleanup(){redis.delete(redis.keys(SeckillV2RedisGateway.prefix(2,1)+"*"));factory.destroy();context.close();}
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
        recovery.syncRedis();
        assertThat(jdbc.queryForObject("select redis_sync_state from seckill_request_v2 where request_id=?",String.class,message.requestId())).isEqualTo("DONE");
    }
}
