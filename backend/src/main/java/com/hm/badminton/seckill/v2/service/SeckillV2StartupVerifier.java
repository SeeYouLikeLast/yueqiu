package com.hm.badminton.seckill.v2.service;

import com.hm.badminton.seckill.v2.mapper.SeckillStockMapper;
import com.hm.badminton.seckill.v2.model.V2States.ActivityState;
import com.hm.badminton.seckill.v2.redis.SeckillV2RedisGateway;
import java.util.Objects;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2StartupVerifier implements ApplicationRunner {
    private final SeckillStockMapper stocks; private final SeckillV2RedisGateway redis;
    private final String nameServer; private final Runnable timerProbe;
    public SeckillV2StartupVerifier(SeckillStockMapper stocks,SeckillV2RedisGateway redis,
        @Value("${rocketmq.name-server:}") String nameServer,@Qualifier("seckillV2TimerProbe") Runnable timerProbe) {
        this.stocks=stocks;this.redis=redis;this.nameServer=nameServer;this.timerProbe=timerProbe;
    }
    @Override public void run(ApplicationArguments ignored) {
        if(nameServer==null || nameServer.isBlank()) throw new IllegalStateException("v2 MQ nameserver is not configured");
        // 1、真正发送并观察延时消息后才开放 v2；名字服务器配置本身不是定时能力证明。
        timerProbe.run();
        int type=0;long activity=0;
        while(true) {
            var batch=stocks.listScanAfter(type,activity,100);
            if(batch.isEmpty()) return;
            for(var stock:batch) {
                type=stock.getType();activity=stock.getActivityId();
                if(stock.getStatus()!=ActivityState.OPEN) continue;
                // 2、仅显式准备完成且代际/商品匹配的活动可随应用启动；不得自动 SET 覆写在售库存。
                var gate=redis.gate(type,activity);
                if(gate==null || !"OPEN".equals(gate.state()) || gate.epoch()!=stock.getCacheEpoch() ||
                    !Objects.equals(gate.productId(),stock.getProductId().toString()) ||
                    !Objects.equals(gate.inventoryId(),stock.getInventoryId()==null?"":stock.getInventoryId().toString()))
                    throw new IllegalStateException("v2 Redis admission gate not prepared: "+type+":"+activity);
            }
        }
    }
}
