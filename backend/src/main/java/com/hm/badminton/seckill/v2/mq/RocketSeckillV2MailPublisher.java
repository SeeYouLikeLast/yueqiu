package com.hm.badminton.seckill.v2.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class RocketSeckillV2MailPublisher implements SeckillV2MailPublisher {
    public static final String TOPIC="hm-seckill-v2-mail";
    private final RocketMQTemplate rocket;private final PaidMailMessage.Codec codec;
    public RocketSeckillV2MailPublisher(RocketMQTemplate rocket,ObjectMapper json){this.rocket=rocket;codec=new PaidMailMessage.Codec(json);}
    @Override public State send(PaidMailMessage message){
        try {
            var result=rocket.syncSend(TOPIC,codec.encode(message),3000);
            return result!=null&&result.getSendStatus()==SendStatus.SEND_OK?State.ACK:State.UNKNOWN;
        }catch(Exception e){return State.UNKNOWN;}
    }
}
