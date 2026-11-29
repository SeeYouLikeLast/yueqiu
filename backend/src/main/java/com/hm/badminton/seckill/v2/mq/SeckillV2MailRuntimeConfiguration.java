package com.hm.badminton.seckill.v2.mq;

import com.hm.badminton.config.SeckillV2Properties;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListenerBeanPostProcessor.AnnotationEnhancer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.mail.MailProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** V2 consumer bounds and private mail configuration, active only with V2 enabled. */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
@EnableConfigurationProperties(MailProperties.class)
public class SeckillV2MailRuntimeConfiguration {
    // 1、独立绑定 MailProperties；SMTP 全缺失时仍构造 v2 私有适配器，不改变普通邮件 sender。
    @Bean
    public AnnotationEnhancer seckillV2MailConsumerConcurrency(SeckillV2Properties settings){
        return (attributes,element)->{
            int concurrency;
            if(element==SeckillV2MailConsumer.class) concurrency=settings.getMailConsumerConcurrency();
            else if(element==SeckillV2CreateConsumer.class) concurrency=settings.getCreateConsumerConcurrency();
            else if(element==SeckillV2TimeoutConsumer.class) concurrency=settings.getTimeoutConsumerConcurrency();
            else return attributes;
            // 2、starter 2.3.1 的组合增强器忽略返回 Map；必须原位修改共享属性，最小/最大线程数才会进容器。
            attributes.put("consumeThreadNumber",concurrency);
            attributes.put("consumeThreadMax",concurrency);
            return attributes;
        };
    }
}
