package com.hm.badminton.seckill.v2.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.seckill.v2.payment.SeckillV2CloseService;
import java.time.Instant;
import org.apache.rocketmq.spring.annotation.*;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
@RocketMQMessageListener(topic=RocketSeckillV2TimeoutPublisher.TOPIC,consumerGroup="hm-seckill-v2-timeout-consumer",
    consumeMode=ConsumeMode.CONCURRENTLY,messageModel=MessageModel.CLUSTERING)
public class SeckillV2TimeoutConsumer implements RocketMQListener<String> {
    private final TimeoutOrderMessage.Codec codec;private final TimerProbeMessage.Codec probes;
    private final SeckillV2CloseService close;private final SeckillV2MessageQuarantine quarantine;
    public SeckillV2TimeoutConsumer(ObjectMapper json,SeckillV2CloseService close,SeckillV2MessageQuarantine quarantine){
        this.codec=new TimeoutOrderMessage.Codec(json);this.probes=new TimerProbeMessage.Codec(json);this.close=close;this.quarantine=quarantine;
    }
    @Override public void onMessage(String payload){
        TimeoutOrderMessage message;
        try{if(probes.isProbe(payload))return;message=codec.decode(payload);}
        catch(IllegalArgumentException e){
            // 1、损坏消息先持久隔离再 ACK；数据库故障必须抛给 Broker 重投。
            quarantine.persist(payload,"MALFORMED_MESSAGE","TIMEOUT");return;
        }
        // 2、消息中的时间只用于解析，订单表状态与期限决定能否关闭。
        close.closeExpiredOrder(message.numericOrderId(),Instant.now());
    }
}
