package com.hm.badminton.seckill.v2.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.config.SeckillV2Properties;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListenerBeanPostProcessor;
import org.apache.rocketmq.spring.support.DefaultRocketMQListenerContainer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.mail.MailProperties;
import org.springframework.boot.autoconfigure.mail.MailSenderAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;

class SeckillV2MailConfigurationTest {
    private final ApplicationContextRunner runner=new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(MailSenderAutoConfiguration.class))
        .withUserConfiguration(SeckillV2MailRuntimeConfiguration.class,SeckillV2SmtpGateway.class,TestProperties.class)
        .withBean(ObjectMapper.class,ObjectMapper::new)
        .withPropertyValues("hm.seckill-v2.enabled=true","hm.seckill-v2.mock-payment-secret=test-only");

    @Test void absentSmtpStillCreatesV2BacklogAdapterWithoutInventingOrdinarySender() {
        runner.run(context->{
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(MailProperties.class);
            assertThat(context).hasSingleBean(SeckillV2SmtpGateway.class);
            assertThat(context.getBean(SeckillV2SmtpGateway.class).configured()).isFalse();
            assertThat(context).doesNotHaveBean(JavaMailSender.class);
        });
    }
    @Test void existingMailAutoConfigurationKeepsOnePropertiesBeanAndSeparateV2Sender() {
        runner.withPropertyValues("spring.mail.host=localhost","spring.mail.port=465","spring.mail.protocol=smtps",
            "spring.mail.username=sender@example.test","spring.mail.password=test-only")
            .run(context->{
                assertThat(context).hasNotFailed();
                assertThat(context).hasSingleBean(MailProperties.class);
                assertThat(context).hasSingleBean(JavaMailSender.class);
                var gateway=context.getBean(SeckillV2SmtpGateway.class);
                assertThat(gateway.configured()).isTrue();
                assertThat(ReflectionTestUtils.getField(gateway,"sender")).isNotSameAs(context.getBean(JavaMailSender.class));
            });
    }
    @Test void nondefaultMailConcurrencyReachesRocketMqContainerMinimumAndMaximum() {
        runner.withPropertyValues("hm.seckill-v2.mail-consumer-concurrency=3","hm.seckill-v2.create-consumer-concurrency=5","hm.seckill-v2.timeout-consumer-concurrency=7").run(context->{
            assertThat(context).hasNotFailed();
            // 1、走 starter 的组合增强器，覆盖其丢弃单个增强器返回 Map 的真实路径。
            var postProcessor=new RocketMQMessageListenerBeanPostProcessor();
            postProcessor.setApplicationContext(context);
            ReflectionTestUtils.invokeMethod(postProcessor,"buildEnhancer");
            var original=SeckillV2MailConsumer.class.getAnnotation(RocketMQMessageListener.class);
            RocketMQMessageListener effective=ReflectionTestUtils.invokeMethod(postProcessor,"enhance",SeckillV2MailConsumer.class,original);
            var container=new DefaultRocketMQListenerContainer();
            container.setRocketMQMessageListener(effective);
            assertThat(container.getConsumeThreadNumber()).isEqualTo(3);
            assertThat(container.getConsumeThreadMax()).isEqualTo(3);

            // 2、三个 v2 业务消费者各自有界；旧消费者和诊断观察器不受这些设置影响。
            var nonMail=SeckillV2CreateConsumer.class.getAnnotation(RocketMQMessageListener.class);
            RocketMQMessageListener nonMailEffective=ReflectionTestUtils.invokeMethod(postProcessor,"enhance",SeckillV2CreateConsumer.class,nonMail);
            var nonMailContainer=new DefaultRocketMQListenerContainer();
            nonMailContainer.setRocketMQMessageListener(nonMailEffective);
            assertThat(nonMailContainer.getConsumeThreadNumber()).isEqualTo(5);
            assertThat(nonMailContainer.getConsumeThreadMax()).isEqualTo(5);
            var timeout=SeckillV2TimeoutConsumer.class.getAnnotation(RocketMQMessageListener.class);
            RocketMQMessageListener timeoutEffective=ReflectionTestUtils.invokeMethod(postProcessor,"enhance",SeckillV2TimeoutConsumer.class,timeout);
            var timeoutContainer=new DefaultRocketMQListenerContainer(); timeoutContainer.setRocketMQMessageListener(timeoutEffective);
            assertThat(timeoutContainer.getConsumeThreadNumber()).isEqualTo(7);
            assertThat(timeoutContainer.getConsumeThreadMax()).isEqualTo(7);
            var legacy=com.hm.badminton.mq.SeckillOrderConsumer.class.getAnnotation(RocketMQMessageListener.class);
            RocketMQMessageListener legacyEffective=ReflectionTestUtils.invokeMethod(postProcessor,"enhance",com.hm.badminton.mq.SeckillOrderConsumer.class,legacy);
            assertThat(legacyEffective.consumeThreadNumber()).isEqualTo(legacy.consumeThreadNumber());
            assertThat(legacyEffective.consumeThreadMax()).isEqualTo(legacy.consumeThreadMax());
        });
    }
    @Configuration(proxyBeanMethods=false)
    @EnableConfigurationProperties(SeckillV2Properties.class)
    static class TestProperties {}
}
