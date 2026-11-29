package com.hm.badminton.seckill.v2.config;

import com.hm.badminton.seckill.v2.support.SeckillV2Clock;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import java.time.Clock;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "hm.seckill-v2", name = "enabled", havingValue = "true")
@MapperScan("com.hm.badminton.seckill.v2.mapper")
public class SeckillV2PersistenceConfig {
    @Bean public SeckillV2Clock seckillV2Clock() { return new SeckillV2Clock(Clock.systemUTC()); }
}
