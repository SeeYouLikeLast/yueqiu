package com.hm.badminton.seckill.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.seckill.v2.mq.*;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.*;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.impl.consumer.ProcessQueue;
import org.apache.rocketmq.client.producer.*;
import org.apache.rocketmq.common.message.*;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SeckillV2TimerProbeReadinessTest {
    @Test void unavailableAssignmentFailsClosedWithinOriginalTotalBudget() {
        var probe=new SeckillV2TimerProbe(mock(RocketMQTemplate.class),new ObjectMapper());
        probe.prepareStart(new DefaultMQPushConsumer("test-only-unassigned"));
        long start=System.nanoTime();
        assertThatThrownBy(probe::run).isInstanceOf(IllegalStateException.class).hasMessageContaining("assignment unavailable");
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)).isLessThan(8000);
    }
    @Test void waitsForEveryBroadcastQueueOffsetBeforePublishingOwnProbe() throws Exception {
        var rocket=mock(RocketMQTemplate.class);var producer=mock(DefaultMQProducer.class);
        when(rocket.getProducer()).thenReturn(producer);
        var probe=new SeckillV2TimerProbe(rocket,new ObjectMapper());
        var consumer=new DefaultMQPushConsumer("test-only-no-start");probe.prepareStart(consumer);
        var rebalance=consumer.getDefaultMQPushConsumerImpl().getRebalanceImpl();
        var first=new MessageQueue(RocketSeckillV2TimeoutPublisher.TOPIC,"test",0);
        var second=new MessageQueue(RocketSeckillV2TimeoutPublisher.TOPIC,"test",1);
        rebalance.getTopicSubscribeInfoTable().put(RocketSeckillV2TimeoutPublisher.TOPIC,Set.of(first,second));
        rebalance.getProcessQueueTable().put(first,new ProcessQueue());
        var published=new CountDownLatch(1);
        try(var executor=Executors.newScheduledThreadPool(2)){
            when(producer.send(any(Message.class),anyLong())).thenAnswer(call->{
                Message message=call.getArgument(0);long timeout=call.getArgument(1);
                assertThat(timeout).isBetween(1L,3000L);
                String body=new String(message.getBody(),StandardCharsets.UTF_8);
                var envelope=new TimerProbeMessage.Codec(new ObjectMapper()).decode(body);
                assertThat(message.getDeliverTimeMs()).isEqualTo(envelope.dueAt());
                executor.schedule(()->probe.onMessage(body),1600,TimeUnit.MILLISECONDS);
                published.countDown();var sent=new SendResult();sent.setSendStatus(SendStatus.SEND_OK);return sent;
            });
            var running=executor.submit(probe);
            assertThat(published.await(150,TimeUnit.MILLISECONDS)).isFalse();
            assertThat(running.isDone()).as("must wait for the second queue offset, not fail or send early").isFalse();
            rebalance.getProcessQueueTable().put(second,new ProcessQueue());
            assertThat(published.await(2,TimeUnit.SECONDS)).isTrue();running.get(4,TimeUnit.SECONDS);
        }
    }
}
