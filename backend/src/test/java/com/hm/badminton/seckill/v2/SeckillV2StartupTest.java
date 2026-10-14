package com.hm.badminton.seckill.v2;

import com.hm.badminton.seckill.v2.mapper.SeckillStockMapper;
import com.hm.badminton.seckill.v2.model.*;
import com.hm.badminton.seckill.v2.redis.SeckillV2RedisGateway;
import com.hm.badminton.seckill.v2.service.SeckillV2StartupVerifier;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SeckillV2StartupTest {
    @Test void openPoolWithoutMatchingRedisGatePreventsV2Startup() {
        var stocks=mock(SeckillStockMapper.class);var redis=mock(SeckillV2RedisGateway.class);
        var stock=new StockRow();stock.setType(2);stock.setActivityId(1L);stock.setProductId(5L);
        stock.setStatus(V2States.ActivityState.OPEN);stock.setCacheEpoch(1L);
        when(stocks.listScanAfter(0,0,100)).thenReturn(List.of(stock));
        var verifier=new SeckillV2StartupVerifier(stocks,redis,"127.0.0.1:29876",()->{});
        assertThatThrownBy(()->verifier.run(null)).isInstanceOf(IllegalStateException.class);
        when(redis.gate(2,1)).thenReturn(new SeckillV2RedisGateway.Gate("OPEN",1,"5","","99.00",1,2));
        when(stocks.listScanAfter(2,1,100)).thenReturn(List.of());
        assertThatCode(()->verifier.run(null)).doesNotThrowAnyException();
        var unavailable=new SeckillV2StartupVerifier(stocks,redis,"127.0.0.1:29876",()->{throw new IllegalStateException("timer unavailable");});
        assertThatThrownBy(()->unavailable.run(null)).isInstanceOf(IllegalStateException.class).hasMessageContaining("timer unavailable");
    }
}
