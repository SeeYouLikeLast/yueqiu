package com.hm.badminton.seckill.v2.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.spring.annotation.*;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
@RocketMQMessageListener(topic=RocketSeckillV2MailPublisher.TOPIC,consumerGroup="hm-seckill-v2-mail-consumer",
    consumeMode=ConsumeMode.CONCURRENTLY,messageModel=MessageModel.CLUSTERING)
public class SeckillV2MailConsumer implements RocketMQListener<String> {
    private final PaidMailMessage.Codec codec;private final SeckillV2MailService service;
    private final SeckillV2MessageQuarantine quarantine;
    public SeckillV2MailConsumer(ObjectMapper json,SeckillV2MailService service,SeckillV2MessageQuarantine quarantine){
        codec=new PaidMailMessage.Codec(json);this.service=service;this.quarantine=quarantine;
    }
    @Override public void onMessage(String payload){
        PaidMailMessage message;
        try{message=codec.decode(payload);}
        catch(IllegalArgumentException e){quarantine.persist(payload,"MALFORMED_MESSAGE","MAIL");return;}
        try{service.deliver(message);}
        catch(SeckillV2MailService.InvalidIdentity e){
            // 1、消息与数据库任务不符先隔离，再 ACK；隔离写库失败让 Broker 重试。
            quarantine.persist(payload,"MAIL_IDENTITY_CONFLICT","MAIL");
        }
    }
}
