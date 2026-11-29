package com.hm.badminton.seckill.v2.mq;

import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class RocketSeckillV2CreatePublisher implements SeckillV2CreatePublisher {
    public static final String TOPIC="hm-seckill-v2-create";
    private final RocketMQTemplate rocket; private final SeckillV2MessageCodec codec;
    public RocketSeckillV2CreatePublisher(RocketMQTemplate rocket,com.fasterxml.jackson.databind.ObjectMapper json) {
        this.rocket=rocket; codec=new SeckillV2MessageCodec(json);
    }
    @Override public State send(CreateOrderMessage message) {
        try {
            var result=rocket.syncSend(TOPIC,codec.encode(message),3000);
            return result!=null && result.getSendStatus()==org.apache.rocketmq.client.producer.SendStatus.SEND_OK?
                State.ACK:State.UNKNOWN;
        } catch(Exception e) {
            // 1、网络异常无法判定 Broker 是否已收下，保留 Redis 凭证并由扫描器重发同一 eventId。
            return State.UNKNOWN;
        }
    }
}
