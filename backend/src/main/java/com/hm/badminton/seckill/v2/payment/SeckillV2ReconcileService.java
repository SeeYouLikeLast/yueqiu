package com.hm.badminton.seckill.v2.payment;

import com.hm.badminton.common.BusinessException;
import com.hm.badminton.config.SeckillV2Properties;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/** Owner-safe distributed gate for the public, user-triggered reconciliation only. */
@Service
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2ReconcileService {
    private final SeckillV2PaymentService payments;private final StringRedisTemplate redis;
    private final SeckillV2Properties properties;
    public SeckillV2ReconcileService(SeckillV2PaymentService payments,StringRedisTemplate redis,SeckillV2Properties properties){
        this.payments=payments;this.redis=redis;this.properties=properties;
    }
    public SeckillV2PaymentService.PaymentView reconcile(long user,long paymentId){
        // 1、先验证支付单归属，未授权的 404 不触碰限流键，也不泄露冷却状态。
        payments.getPayment(user,paymentId);
        Boolean admitted;
        try {admitted=redis.opsForValue().setIfAbsent("sk:v2:payment:reconcile:u:"+user,"1",
            Duration.ofSeconds(properties.getReconcileCooldownSeconds()));}
        catch(RuntimeException e){throw new BusinessException(503,"支付查单暂不可用，请稍后重试");}
        if(admitted==null)throw new BusinessException(503,"支付查单暂不可用，请稍后重试");
        if(!admitted)throw new BusinessException(429,"支付查单过于频繁，请稍后重试");
        // 2、原子分布式键仅保护公开 POST；后台查单与只读 GET 不共享其冷却窗口。
        return payments.reconcile(user,paymentId);
    }
}
