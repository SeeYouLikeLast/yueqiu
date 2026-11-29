package com.hm.badminton.seckill.v2;

import com.hm.badminton.config.SeckillV2Properties;
import com.hm.badminton.seckill.v2.events.*;
import com.hm.badminton.seckill.v2.mapper.*;
import com.hm.badminton.seckill.v2.mq.*;
import com.hm.badminton.seckill.v2.redis.SeckillV2RedisGateway;
import com.hm.badminton.seckill.v2.service.*;
import com.hm.badminton.seckill.v2.support.SeckillV2Clock;
import com.hm.badminton.dto.LoginUser;
import com.hm.badminton.utils.UserContext;
import java.time.*;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SeckillV2ReleaseNotificationTest {
    AnnotationConfigApplicationContext context;
    JdbcTemplate jdbc; SeckillV2RecoveryService recovery; SeckillV2RedisGateway redis;
    UserContext users=new UserContext(); MockHttpServletResponse response;
    CreateOrderMessage message; TransactionTemplate tx;
    @BeforeEach void setup() throws Exception {
        context=new AnnotationConfigApplicationContext(SeckillV2QuotaTest.Config.class,SeckillV2CreateTest.Config.class);
        context.getBeanFactory().registerSingleton("recoveryProperties",new SeckillV2Properties());
        jdbc=context.getBean(JdbcTemplate.class);
        tx=new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        var now=SeckillV2CreateTest.NOW;
        message=new CreateOrderMessage(java.util.UUID.randomUUID().toString(),"4000000000000000001","7",2,"1","5",null,1,
            "99.00","CNY",now.toEpochMilli(),now.plusSeconds(30).toEpochMilli(),1,"a".repeat(64));
        // 1、构造已关闭、仍等待 Redis 释放的持久化请求；不需要创建或支付真实订单。
        context.getBean(SeckillV2OrderService.class).abortRequest(message,"QUEUE_TIMEOUT");
        redis=mock(SeckillV2RedisGateway.class);
        when(redis.read(2,1,1,message.requestId())).thenReturn(new SeckillV2RedisGateway.Receipt(message,"HELD"));
        when(redis.release(eq(message),anyLong())).thenReturn("APPLIED");
        recovery=new SeckillV2RecoveryService(redis,mock(SeckillV2AdmissionService.class),context.getBean(SeckillV2OrderService.class),
            context.getBean(SeckillStockMapper.class),context.getBean(SeckillRequestMapper.class),mock(SeckillV2MessageQuarantine.class),
            new SeckillV2Clock(Clock.fixed(now.plusSeconds(31),ZoneOffset.UTC)));
        context.getAutowireCapableBeanFactory().autowireBean(recovery);
        users.set(new LoginUser(7L,"","","",""));
        response=MockMvcBuilders.standaloneSetup(new SeckillEventController(context.getBean(SeckillEventHub.class),users)).build()
            .perform(get("/seckill/v2/events")).andReturn().getResponse();
        await("event:ready");
    }
    @AfterEach void cleanup(){users.clear();context.close();}
    String state(){return jdbc.queryForObject("select redis_sync_state from seckill_request_v2 where request_id=?",String.class,message.requestId());}
    void await(String text) throws Exception {
        long deadline=System.nanoTime()+2_000_000_000L;
        while(!response.getContentAsString().contains(text) && System.nanoTime()<deadline)Thread.sleep(10);
        assertThat(response.getContentAsString()).contains(text);
    }
    @Test void releaseCompletionNotifiesAfterCommitAndDuplicateScanDoesNotRepeat() throws Exception {
        tx.executeWithoutResult(s->{
            recovery.syncRedis();
            assertThat(state()).isEqualTo("DONE");
            assertThat(response.getContentAsByteArray()).asString().doesNotContain("seckill.changed");
        });
        await(message.requestId());
        recovery.syncRedis();
        assertThat(response.getContentAsString().split("event:seckill.changed",-1)).hasSize(2);
        verify(redis,times(1)).release(eq(message),anyLong());
    }
    @Test void redisFailureRetainsPendingStateAndDoesNotNotify() throws Exception {
        when(redis.release(eq(message),anyLong())).thenThrow(new IllegalStateException("unavailable"));
        recovery.syncRedis();
        assertThat(state()).isEqualTo("PENDING");
        assertThat(response.getContentAsString()).doesNotContain("seckill.changed");
    }
    @Test void lostLeaseCannotAnnounceCompletion() throws Exception {
        when(redis.release(eq(message),anyLong())).thenAnswer(call->{
            jdbc.update("update seckill_request_v2 set redis_lease_token='new-owner' where request_id=?",message.requestId());
            return "APPLIED";
        });
        recovery.syncRedis();
        assertThat(state()).isEqualTo("PENDING");
        assertThat(response.getContentAsString()).doesNotContain("seckill.changed");
    }
    @Test void databaseRollbackDoesNotNotifyAndIdempotentRetryCanComplete() throws Exception {
        tx.executeWithoutResult(s->{recovery.syncRedis();s.setRollbackOnly();});
        assertThat(state()).isEqualTo("PENDING");
        assertThat(response.getContentAsString()).doesNotContain("seckill.changed");
        when(redis.release(eq(message),anyLong())).thenReturn("ALREADY");
        recovery.syncRedis();
        await(message.requestId());
        assertThat(state()).isEqualTo("DONE");
    }
}
