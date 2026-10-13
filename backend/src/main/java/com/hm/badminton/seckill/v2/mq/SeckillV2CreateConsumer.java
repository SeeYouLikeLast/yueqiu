package com.hm.badminton.seckill.v2.mq;

import com.hm.badminton.seckill.v2.service.SeckillV2OrderService;
import org.apache.rocketmq.spring.annotation.*;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
@RocketMQMessageListener(topic=RocketSeckillV2CreatePublisher.TOPIC,
    consumerGroup="hm-seckill-v2-create-consumer",consumeMode=ConsumeMode.CONCURRENTLY,
    messageModel=MessageModel.CLUSTERING)
public class SeckillV2CreateConsumer implements RocketMQListener<String> {
    private final SeckillV2MessageCodec codec; private final SeckillV2OrderService orders;
    private final SeckillV2MessageQuarantine quarantine;
    public SeckillV2CreateConsumer(SeckillV2MessageCodec c,SeckillV2OrderService o,SeckillV2MessageQuarantine q) {
        codec=c;orders=o;quarantine=q;
    }
    @Override public void onMessage(String payload) {
        CreateOrderMessage message;
        try {message=codec.decode(payload);}
        catch(IllegalArgumentException e) {quarantine.persist(payload,"MALFORMED_MESSAGE");return;}
        try {orders.createPendingOrder(message);}
        catch(SeckillV2OrderService.IdentityConflict e) {
            // 2、全局 requestId 碰撞不可用当前消息补偿其他人的预占；持久隔离后 ACK。
            quarantine.persist(payload,"REQUEST_IDENTITY_CONFLICT");
        }
    }
}
