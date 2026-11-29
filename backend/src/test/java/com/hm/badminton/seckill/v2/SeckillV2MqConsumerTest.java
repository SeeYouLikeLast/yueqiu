package com.hm.badminton.seckill.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.seckill.v2.mq.*;
import com.hm.badminton.seckill.v2.service.SeckillV2OrderService;
import com.hm.badminton.seckill.v2.support.SeckillV2IdAllocator;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SeckillV2MqConsumerTest {
    JdbcTemplate jdbc; SeckillV2CreateConsumer consumer; SeckillV2OrderService orders;
    @BeforeEach void setup() throws Exception {
        jdbc=SeckillV2SchemaTest.database();
        orders=mock(SeckillV2OrderService.class);
        var quarantine=new SeckillV2MessageQuarantine(jdbc,
            new SeckillV2IdAllocator(jdbc,new DataSourceTransactionManager(jdbc.getDataSource())));
        consumer=new SeckillV2CreateConsumer(new SeckillV2MessageCodec(new ObjectMapper()),orders,quarantine);
    }
    @AfterAll static void cleanup() {SeckillV2SchemaTest.cleanupMysql();}
    @Test void malformedMessageIsPersistedBeforeAck() {
        consumer.onMessage("{broken");
        assertThat(jdbc.queryForObject("select count(*) from seckill_recovery_task where kind='CREATE' and status='MANUAL'",Integer.class)).isEqualTo(1);
    }
    @Test void globalRequestIdentityConflictIsQuarantinedWithoutReleasingAnotherReservation() {
        var m=new CreateOrderMessage(UUID.randomUUID().toString(),"4000000000000000001","7",2,"1","5",null,
            1,"99.00","CNY",1000,31000,1,"a".repeat(64));
        when(orders.createPendingOrder(m)).thenThrow(new SeckillV2OrderService.IdentityConflict());
        consumer.onMessage(new SeckillV2MessageCodec(new ObjectMapper()).encode(m));
        assertThat(jdbc.queryForObject("select count(*) from seckill_recovery_task where kind='CREATE' and status='MANUAL'",Integer.class)).isEqualTo(1);
    }
    @Test void temporaryDatabaseFailureEscapesForBrokerRetry() {
        var m=new CreateOrderMessage(UUID.randomUUID().toString(),"4000000000000000001","7",2,"1","5",null,
            1,"99.00","CNY",1000,31000,1,"a".repeat(64));
        when(orders.createPendingOrder(m)).thenThrow(new IllegalStateException("database unavailable"));
        assertThatThrownBy(()->consumer.onMessage(new SeckillV2MessageCodec(new ObjectMapper()).encode(m)))
            .isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("select count(*) from seckill_recovery_task",Integer.class)).isZero();
    }
}
