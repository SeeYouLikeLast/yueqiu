package com.hm.badminton.seckill.v2;

import com.hm.badminton.seckill.v2.mapper.*;
import com.hm.badminton.seckill.v2.model.*;
import com.hm.badminton.seckill.v2.redis.SeckillV2RedisGateway;
import com.hm.badminton.seckill.v2.service.SeckillV2QueryService;
import com.hm.badminton.seckill.v2.service.SeckillV2OrderStateReader;
import com.hm.badminton.seckill.v2.support.SeckillV2Clock;
import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SeckillV2QueryTest {
    @Test void unpreparedRedisGateCannotAdvertisePurchasableActivity() {
        var activities=mock(SeckillActivityV2Mapper.class);var stocks=mock(SeckillStockMapper.class);
        var redis=mock(SeckillV2RedisGateway.class);
        var a=new ActivityRow(); a.setActivityId(1L);a.setType(2);a.setProductId(5L);
        a.setProductName("racket");a.setSeckillPrice(new BigDecimal("99.00"));
        a.setStartAt(LocalDateTime.of(2026,10,13,10,0));a.setEndAt(LocalDateTime.of(2026,10,13,12,0));
        var stock=new StockRow();stock.setStatus(V2States.ActivityState.OPEN);stock.setAvailableStock(2);
        stock.setCacheEpoch(1L);stock.setProductId(5L);
        when(activities.list(2,null,null,100)).thenReturn(List.of(a));when(stocks.select(2,1)).thenReturn(stock);
        var query=new SeckillV2QueryService(activities,stocks,mock(SeckillRequestMapper.class),
            mock(SeckillOrderV2Mapper.class),redis,new SeckillV2Clock(Clock.fixed(
                Instant.parse("2026-10-13T03:00:00Z"),ZoneOffset.UTC)));
        assertThat(query.activities(2,null,null).getFirst().purchasable()).isFalse();
        when(redis.gate(2,1)).thenReturn(new SeckillV2RedisGateway.Gate("OPEN",1,"5","","99.00",
            Instant.parse("2026-10-13T02:00:00Z").toEpochMilli(),Instant.parse("2026-10-13T04:00:00Z").toEpochMilli()));
        assertThat(query.activities(2,null,null).getFirst().purchasable()).isTrue();
    }
    @Test void locallyClosedPaymentRemovesCashierPermissionEvenBeforeOrderCloses() {
        var orders=mock(SeckillOrderV2Mapper.class);var state=mock(SeckillV2OrderStateReader.class);
        var order=new OrderRow();order.setId(10L);order.setUserId(1L);order.setOrderNo("SK10");order.setRequestId("request-10");
        order.setType(2);order.setActivityId(1L);order.setProductId(5L);order.setProductSnapshot("{}");order.setQuantity(1);
        order.setAmount(new BigDecimal("99.00"));order.setCurrency("CNY");order.setStatus(V2States.OrderState.WAIT_PAY);
        order.setPayExpireAt(LocalDateTime.of(2026,10,13,3,15));order.setCreatedAt(LocalDateTime.of(2026,10,13,3,0));
        when(orders.selectById(10)).thenReturn(order);
        when(state.read(10)).thenReturn(new SeckillV2OrderStateReader.State("77","CLOSED",null,"NOT_CREATED",false));
        var query=new SeckillV2QueryService(mock(SeckillActivityV2Mapper.class),mock(SeckillStockMapper.class),
            mock(SeckillRequestMapper.class),orders,mock(SeckillV2RedisGateway.class),
            new SeckillV2Clock(Clock.fixed(Instant.parse("2026-10-13T03:01:00Z"),ZoneOffset.UTC)),state);
        assertThat(query.order(1,10).canPay()).isFalse();
    }
}
