package com.hm.badminton.seckill.v2.payment;

import com.hm.badminton.config.SeckillV2Properties;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2PaymentConfig {
    @Bean PaymentCallbackSignature paymentCallbackSignature(SeckillV2Properties props){
        return new PaymentCallbackSignature(props.getMockPaymentKeyId(),props.getMockPaymentSecret(),Clock.systemUTC());
    }
}
