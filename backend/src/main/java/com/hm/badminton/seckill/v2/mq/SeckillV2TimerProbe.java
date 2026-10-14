package com.hm.badminton.seckill.v2.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.UUID;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.apache.rocketmq.spring.annotation.*;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component("seckillV2TimerProbe")
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
@RocketMQMessageListener(topic=RocketSeckillV2TimeoutPublisher.TOPIC,consumerGroup="hm-seckill-v2-timer-probe",
    consumeMode=ConsumeMode.CONCURRENTLY,messageModel=MessageModel.BROADCASTING)
public class SeckillV2TimerProbe implements Runnable,RocketMQListener<String> {
    private final RocketMQTemplate rocket;private final TimerProbeMessage.Codec codec;
    private volatile String expectedProbeId;private volatile long expectedDelivery,earliestDelivery;private volatile boolean deliveredEarly;
    private volatile CountDownLatch receipt;
    public SeckillV2TimerProbe(RocketMQTemplate rocket,ObjectMapper json){this.rocket=rocket;this.codec=new TimerProbeMessage.Codec(json);}
    @Override public synchronized void run(){
        long now=Instant.now().toEpochMilli();long due=now+2000;
        CountDownLatch latch=new CountDownLatch(1);receipt=latch;expectedDelivery=due;earliestDelivery=now+1500;deliveredEarly=false;
        String probeId=UUID.randomUUID().toString();expectedProbeId=probeId;
        // 1、独立 TIMER_PROBE 信封没有订单 ID；广播消费者只接受本实例 UUID 的到期回执。
        try {var sent=rocket.syncSendDeliverTimeMills(RocketSeckillV2TimeoutPublisher.TOPIC,
            codec.encode(new TimerProbeMessage(probeId,due)),due);
            if(sent==null || sent.getSendStatus()!=SendStatus.SEND_OK)throw new IllegalStateException("v2 MQ2 timer probe publish failed");
        }catch(RuntimeException e){throw new IllegalStateException("v2 MQ2 timer probe publish failed",e);}
        try {if(!latch.await(8,TimeUnit.SECONDS) || deliveredEarly)
            throw new IllegalStateException("v2 MQ2 timer delivery unavailable or early");}
        catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException("v2 MQ2 timer probe interrupted",e);}
        finally{receipt=null;}
    }
    @Override public void onMessage(String payload){
        TimerProbeMessage message;
        try{message=codec.decode(payload);}catch(IllegalArgumentException e){return;}
        CountDownLatch latch=receipt;
        if(latch!=null && message.probeId().equals(expectedProbeId) && message.dueAt()==expectedDelivery){
            if(Instant.now().toEpochMilli()<earliestDelivery)deliveredEarly=true;
            latch.countDown();
        }
    }
}
