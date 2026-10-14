package com.hm.badminton.seckill.v2.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class RocketSeckillV2TimeoutPublisher implements SeckillV2TimeoutPublisher {
    public static final String TOPIC="hm-seckill-v2-timeout";
    private final RocketMQTemplate rocket;private final TimeoutOrderMessage.Codec codec;
    public RocketSeckillV2TimeoutPublisher(RocketMQTemplate rocket,ObjectMapper json){this.rocket=rocket;this.codec=new TimeoutOrderMessage.Codec(json);}
    @Override public State send(TimeoutOrderMessage message){
        try {
            // 1、starter 2.3.1 的绝对毫秒定时 API；重投仍使用订单持久化的 closeCheckAt。
            var result=rocket.syncSendDeliverTimeMills(TOPIC,codec.encode(message),message.closeCheckAt());
            return result!=null && result.getSendStatus()==SendStatus.SEND_OK?State.ACK:State.UNKNOWN;
        } catch(Exception e){return State.UNKNOWN;}
    }
}
