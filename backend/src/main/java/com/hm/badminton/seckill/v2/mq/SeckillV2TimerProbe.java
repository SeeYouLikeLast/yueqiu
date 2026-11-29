package com.hm.badminton.seckill.v2.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.locks.LockSupport;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.apache.rocketmq.spring.annotation.*;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.apache.rocketmq.spring.core.RocketMQPushConsumerLifecycleListener;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component("seckillV2TimerProbe")
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
@RocketMQMessageListener(topic=RocketSeckillV2TimeoutPublisher.TOPIC,consumerGroup="hm-seckill-v2-timer-probe",
    consumeMode=ConsumeMode.CONCURRENTLY,messageModel=MessageModel.BROADCASTING)
public class SeckillV2TimerProbe implements Runnable,RocketMQListener<String>,RocketMQPushConsumerLifecycleListener {
    private final RocketMQTemplate rocket;private final TimerProbeMessage.Codec codec;
    private volatile String expectedProbeId;private volatile long expectedDelivery,earliestDelivery;private volatile boolean deliveredEarly;
    private volatile CountDownLatch receipt;
    private volatile DefaultMQPushConsumer observer;
    public SeckillV2TimerProbe(RocketMQTemplate rocket,ObjectMapper json){this.rocket=rocket;this.codec=new TimerProbeMessage.Codec(json);}
    @Override public void prepareStart(DefaultMQPushConsumer consumer){
        // 0、广播消费者不会自动以 PID 隔离 clientId；每个探针实例有独立名字，避免同机实例互相挤占。
        // starter 2.3.1 不解析 instanceName 的属性占位符，必须在启动生命周期中设置实际值。
        consumer.setInstanceName("hm-v2-timer-"+UUID.randomUUID());
        observer=consumer;
    }
    @Override public synchronized void run(){
        long budgetUntil=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        // 1、client 5.3.0 RebalanceImpl 先计算 LAST_OFFSET，再登记 processQueueTable。
        // 等广播订阅的全部分区完成这个步骤后才发探针，避免首次分配从最新位置跳过自己的回执。
        // 该固定版本适配仅用于诊断；缺路由/分区始终失败关闭，不改业务消费者的消费起点。
        while(!observerOffsetsReady()){
            if(budgetUntil-System.nanoTime()<=TimeUnit.SECONDS.toNanos(2))
                throw new IllegalStateException("v2 MQ2 timer observer assignment unavailable");
            if(Thread.currentThread().isInterrupted())throw new IllegalStateException("v2 MQ2 timer probe interrupted");
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
        long now=Instant.now().toEpochMilli();long due=now+2000;
        long sendBudgetMillis=Math.min(3000,TimeUnit.NANOSECONDS.toMillis(budgetUntil-System.nanoTime())-2000);
        if(sendBudgetMillis<=0)throw new IllegalStateException("v2 MQ2 timer probe budget exhausted");
        CountDownLatch latch=new CountDownLatch(1);receipt=latch;expectedDelivery=due;earliestDelivery=now+1500;deliveredEarly=false;
        String probeId=UUID.randomUUID().toString();expectedProbeId=probeId;
        // 2、独立 TIMER_PROBE 没有订单 ID；直接使用同一 template 的客户端超时重载，发送也受总预算约束。
        // starter 2.3.1 的 syncSendDeliverTimeMills 没有 timeout 重载，不能靠只缩短 latch 等待限制总时长。
        try {
            var message=new Message(RocketSeckillV2TimeoutPublisher.TOPIC,codec.encode(new TimerProbeMessage(probeId,due)).getBytes(StandardCharsets.UTF_8));
            message.setDeliverTimeMs(due);
            var sent=rocket.getProducer().send(message,sendBudgetMillis);
            if(sent==null || sent.getSendStatus()!=SendStatus.SEND_OK)throw new IllegalStateException("v2 MQ2 timer probe publish failed");
        }catch(Exception e){receipt=null;throw new IllegalStateException("v2 MQ2 timer probe publish failed",e);}
        try {long remaining=budgetUntil-System.nanoTime();if(remaining<=0 || !latch.await(remaining,TimeUnit.NANOSECONDS) || deliveredEarly)
            throw new IllegalStateException("v2 MQ2 timer delivery unavailable or early");}
        catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException("v2 MQ2 timer probe interrupted",e);}
        finally{receipt=null;}
    }
    private boolean observerOffsetsReady(){
        DefaultMQPushConsumer consumer=observer;if(consumer==null)return false;
        var rebalance=consumer.getDefaultMQPushConsumerImpl().getRebalanceImpl();
        var queues=rebalance.getTopicSubscribeInfoTable().get(RocketSeckillV2TimeoutPublisher.TOPIC);
        if(queues==null || queues.isEmpty())return false;
        for(var queue:queues){var process=rebalance.getProcessQueueTable().get(queue);if(process==null || process.isDropped())return false;}
        return true;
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
