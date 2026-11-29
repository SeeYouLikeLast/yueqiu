package com.hm.badminton.seckill.v2;

import com.hm.badminton.config.SeckillV2Properties;
import com.hm.badminton.seckill.v2.mapper.*;
import com.hm.badminton.seckill.v2.model.*;
import com.hm.badminton.seckill.v2.mq.*;
import com.hm.badminton.seckill.v2.redis.SeckillV2RedisGateway;
import com.hm.badminton.seckill.v2.service.*;
import com.hm.badminton.seckill.v2.support.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfSystemProperty(named="seckillV2.redis",matches="true")
class SeckillV2AdmissionTest {
    static final Instant NOW=Instant.parse("2026-10-13T03:00:00Z");
    LettuceConnectionFactory factory; StringRedisTemplate redis; SeckillV2RedisGateway gateway;
    SeckillV2AdmissionService service; SeckillV2CreatePublisher publisher; SeckillRequestMapper requests;
    SeckillActivityV2Mapper activities; SeckillStockMapper stocks; SeckillOrderV2Mapper orders;
    SeckillV2IdAllocator ids; ActivityRow activeActivity; StockRow activeStock;
    long activity; String prefix;
    @BeforeEach void setup() {
        factory=new LettuceConnectionFactory("127.0.0.1",26379); factory.afterPropertiesSet(); factory.start();
        redis=new StringRedisTemplate(factory); gateway=new SeckillV2RedisGateway(redis,new com.fasterxml.jackson.databind.ObjectMapper());
        activity=Math.abs(System.nanoTime()); prefix=SeckillV2RedisGateway.prefix(2,activity);
        gateway.prepare(2,activity,1,1,5,null,"99.00",NOW.minusSeconds(60).toEpochMilli(),NOW.plusSeconds(60).toEpochMilli());
        activities=mock(SeckillActivityV2Mapper.class); stocks=mock(SeckillStockMapper.class);
        requests=mock(SeckillRequestMapper.class); orders=mock(SeckillOrderV2Mapper.class);
        ids=mock(SeckillV2IdAllocator.class); publisher=mock(SeckillV2CreatePublisher.class);
        AtomicInteger issued=new AtomicInteger(); when(ids.nextId()).thenAnswer(i->4000000000000000001L+issued.getAndIncrement());
        ActivityRow a=new ActivityRow(); a.setActivityId(activity); a.setProductId(5L); a.setType(2); a.setFlowVersion(2);
        a.setStatus(1); a.setSeckillPrice(new BigDecimal("99.00")); a.setStartAt(LocalDateTime.of(2026,10,13,10,0));
        a.setEndAt(LocalDateTime.of(2026,10,13,12,0));
        StockRow s=new StockRow(); s.setType(2); s.setActivityId(activity); s.setProductId(5L);
        s.setStatus(V2States.ActivityState.OPEN); s.setCacheEpoch(1L); s.setAvailableStock(1);
        when(activities.select(2,activity)).thenReturn(a); when(stocks.select(2,activity)).thenReturn(s);
        activeActivity=a;activeStock=s;
        service=serviceAt(NOW,gateway);
    }
    SeckillV2AdmissionService serviceAt(Instant at,SeckillV2RedisGateway source) {
        SeckillV2Clock clock=new SeckillV2Clock(Clock.fixed(at,ZoneOffset.UTC));
        SeckillV2QueryService query=new SeckillV2QueryService(activities,stocks,requests,orders,source,clock);
        return new SeckillV2AdmissionService(activities,stocks,requests,source,publisher,ids,query,clock,new SeckillV2Properties());
    }
    @AfterEach void cleanup() {redis.delete(redis.keys(prefix+"*"));factory.destroy();}
    @Test void duplicateRequestStillReturnsOriginalReceiptAfterSellout() {
        when(publisher.send(any())).thenReturn(SeckillV2CreatePublisher.State.ACK);
        String id=UUID.randomUUID().toString();
        var first=service.submit(7,2,activity,id); var retry=service.submit(7,2,activity,id);
        assertThat(first.state()).isEqualTo("QUEUING"); assertThat(retry.state()).isEqualTo("QUEUING");
        assertThat(redis.opsForValue().get(prefix+":e:1:stock")).isEqualTo("0");
        assertThat(redis.opsForZSet().size(prefix+":e:1:pending")).isEqualTo(1);
    }
    @Test void springNonNullJsonCanAdmitEquipmentWithoutOptionalInventoryId() {
        // Boot application.yml uses NON_NULL: equipment's optional inventoryId is absent on the wire.
        var json=new com.fasterxml.jackson.databind.ObjectMapper().setSerializationInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL);
        var bootGateway=new SeckillV2RedisGateway(redis,json);
        when(publisher.send(any())).thenReturn(SeckillV2CreatePublisher.State.ACK);
        var result=serviceAt(NOW,bootGateway).submit(7,2,activity,UUID.randomUUID().toString());
        assertThat(result.state()).isEqualTo("QUEUING");
        assertThat(redis.opsForValue().get(prefix+":e:1:stock")).isEqualTo("0");
        assertThat(bootGateway.readExisting(2,activity,result.requestId()).message().inventoryId()).isNull();
    }
    @Test void unknownSendLeavesReservationAndAnotherUserCannotBuyIt() {
        when(publisher.send(any())).thenReturn(SeckillV2CreatePublisher.State.UNKNOWN);
        String id=UUID.randomUUID().toString();
        assertThat(service.submit(7,2,activity,id).state()).isEqualTo("CONFIRMING");
        assertThatThrownBy(()->service.submit(8,2,activity,UUID.randomUUID().toString()))
            .isInstanceOf(com.hm.badminton.common.BusinessException.class);
        assertThat(redis.opsForValue().get(prefix+":e:1:stock")).isEqualTo("0");
        assertThat(redis.opsForZSet().size(prefix+":e:1:pending")).isEqualTo(1);
        assertThat(redis.opsForZSet().size(prefix+":e:1:dispatch")).isEqualTo(1);
    }
    @Test void sameUserDifferentRequestCannotStealOwner() {
        when(publisher.send(any())).thenReturn(SeckillV2CreatePublisher.State.ACK);
        String original=UUID.randomUUID().toString(); service.submit(7,2,activity,original);
        var recovered=service.submit(7,2,activity,UUID.randomUUID().toString());
        assertThat(recovered.requestId()).isEqualTo(original);
        assertThat(recovered.state()).isEqualTo("QUEUING");
        assertThat(redis.opsForHash().get(prefix+":e:1:owners","7")).isEqualTo(original+":HELD");
        assertThat(redis.opsForZSet().size(prefix+":e:1:pending")).isEqualTo(1);
    }
    @Test void sameRequestAfterActivityEndedAndEpochChangedReturnsOriginalReceipt() {
        when(publisher.send(any())).thenReturn(SeckillV2CreatePublisher.State.UNKNOWN);
        String id=UUID.randomUUID().toString();service.submit(7,2,activity,id);
        activeActivity.setStatus(0);activeStock.setStatus(V2States.ActivityState.ENDED);activeStock.setCacheEpoch(2L);
        redis.opsForHash().put(prefix+":gate","state","PAUSED");
        redis.opsForHash().put(prefix+":gate","epoch","2");
        var retry=serviceAt(NOW.plusSeconds(7200),gateway).submit(7,2,activity,id);
        assertThat(retry.requestId()).isEqualTo(id);
        assertThat(retry.state()).isEqualTo("CONFIRMING");
        assertThat(redis.opsForValue().get(prefix+":e:1:stock")).isEqualTo("0");
    }
    @Test void postReservationPublishFailureStillReturnsConfirmingAndKeepsReceipt() {
        when(publisher.send(any())).thenReturn(SeckillV2CreatePublisher.State.ACK);
        var faulty=spy(gateway);
        doThrow(new IllegalStateException("redis publish timeout")).when(faulty).published(any(),anyString(),anyLong(),eq(true));
        String id=UUID.randomUUID().toString();
        var response=serviceAt(NOW,faulty).submit(7,2,activity,id);
        assertThat(response.state()).isEqualTo("CONFIRMING");
        assertThat(gateway.read(2,activity,1,id).message().requestId()).isEqualTo(id);
        assertThat(redis.opsForValue().get(prefix+":e:1:stock")).isEqualTo("0");
        assertThat(redis.opsForZSet().size(prefix+":e:1:pending")).isEqualTo(1);
        assertThat(redis.opsForZSet().size(prefix+":e:1:dispatch")).isEqualTo(1);
    }
    @Test void unknownSendIsRetriedWithSameReceiptAndAckRemovesDispatchOnly() {
        when(publisher.send(any())).thenReturn(SeckillV2CreatePublisher.State.UNKNOWN,SeckillV2CreatePublisher.State.ACK);
        String id=UUID.randomUUID().toString(); service.submit(7,2,activity,id);
        assertThat(redis.opsForZSet().size(prefix+":e:1:dispatch")).isEqualTo(1);
        var first=gateway.read(2,activity,1,id).message();
        var later=new SeckillV2RecoveryService(gateway,service,mock(SeckillV2OrderService.class),
            mock(SeckillStockMapper.class),requests,mock(SeckillV2MessageQuarantine.class),
            new SeckillV2Clock(Clock.fixed(NOW.plusSeconds(2),ZoneOffset.UTC)));
        later.retryPartition(2,activity,1,10);
        assertThat(gateway.read(2,activity,1,id).message()).isEqualTo(first);
        assertThat(gateway.read(2,activity,1,id).state()).isEqualTo("PUBLISHED");
        assertThat(redis.opsForZSet().size(prefix+":e:1:dispatch")).isZero();
        assertThat(redis.opsForZSet().size(prefix+":e:1:pending")).isEqualTo(1);
    }
}
