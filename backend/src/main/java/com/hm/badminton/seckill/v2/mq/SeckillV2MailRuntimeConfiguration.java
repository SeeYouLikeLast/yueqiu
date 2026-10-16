package com.hm.badminton.seckill.v2.mq;

import com.hm.badminton.config.SeckillV2Properties;
import java.util.HashMap;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListenerBeanPostProcessor.AnnotationEnhancer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.mail.MailProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** v2 mail can retain a WAITING backlog even when Boot does not create an ordinary SMTP sender. */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
@EnableConfigurationProperties(MailProperties.class)
public class SeckillV2MailRuntimeConfiguration {
    // 1、独立绑定 MailProperties；SMTP 全缺失时仍构造 v2 私有适配器，不改变普通邮件 sender。
    @Bean
    public AnnotationEnhancer seckillV2MailConsumerConcurrency(SeckillV2Properties settings){
        return (attributes,element)->{
            if(element!=SeckillV2MailConsumer.class)return attributes;
            // 2、starter 2.3.1 在注册容器前增强注解；最小/最大线程数必须同时采用已校验的 v2 配置。
            var tuned=new HashMap<>(attributes);
            tuned.put("consumeThreadNumber",settings.getMailConsumerConcurrency());
            tuned.put("consumeThreadMax",settings.getMailConsumerConcurrency());
            return tuned;
        };
    }
}
