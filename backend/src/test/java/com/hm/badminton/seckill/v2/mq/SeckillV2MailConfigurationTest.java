package com.hm.badminton.seckill.v2.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.config.SeckillV2Properties;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListenerBeanPostProcessor.AnnotationEnhancer;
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
import org.springframework.core.annotation.AnnotationUtils;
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
        runner.withPropertyValues("hm.seckill-v2.mail-consumer-concurrency=3").run(context->{
            assertThat(context).hasNotFailed();
            var original=SeckillV2MailConsumer.class.getAnnotation(RocketMQMessageListener.class);
            var attributes=AnnotationUtils.getAnnotationAttributes(original);
            var tuned=context.getBean(AnnotationEnhancer.class).apply(attributes,SeckillV2MailConsumer.class);
            var effective=AnnotationUtils.synthesizeAnnotation(tuned,RocketMQMessageListener.class,null);
            var container=new DefaultRocketMQListenerContainer();
            container.setRocketMQMessageListener(effective);
            assertThat(container.getConsumeThreadNumber()).isEqualTo(3);
            assertThat(container.getConsumeThreadMax()).isEqualTo(3);
        });
    }
    @Configuration(proxyBeanMethods=false)
    @EnableConfigurationProperties(SeckillV2Properties.class)
    static class TestProperties {}
}
