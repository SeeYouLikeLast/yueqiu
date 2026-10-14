package com.hm.badminton.seckill.v2.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.hm.badminton.common.*;
import com.hm.badminton.seckill.v2.payment.MockPaymentService;
import com.hm.badminton.utils.UserContext;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/mock-payments")
@ConditionalOnExpression("${hm.seckill-v2.enabled:false} and ${hm.seckill-v2.mock-payment-enabled:true}")
public class MockPaymentController {
    public record MockPayResult(String merchantPaymentNo,String providerStatus,Long paidAt,String orderStatus,String message){}
    private final MockPaymentService provider;private final UserContext users;
    public MockPaymentController(MockPaymentService provider,UserContext users){this.provider=provider;this.users=users;}
    @PostMapping("/{merchantPaymentNo}/confirm")
    public ApiResponse<?> confirm(@PathVariable String merchantPaymentNo,@RequestBody JsonNode body){
        long user=users.requireUserId();
        if(body==null || !body.isObject() || body.size()!=1 || !body.path("attemptId").isTextual())throw new BusinessException(422,"只允许 attemptId");
        String attempt=body.path("attemptId").asText();try{UUID.fromString(attempt);}catch(Exception e){throw new BusinessException(422,"attemptId 必须是 UUID");}
        try {
            var fact=provider.confirm(user,merchantPaymentNo,attempt);
            Long paid=fact.paidAt()==null?null:com.hm.badminton.seckill.v2.support.SeckillV2Clock.toInstant(fact.paidAt()).toEpochMilli();
            return ApiResponse.ok(new MockPayResult(merchantPaymentNo,fact.status(),paid,null,"模拟支付已记录，订单确认可能稍后完成"));
        } catch(IllegalArgumentException e){throw new BusinessException(404,"支付单不存在");}
          catch(IllegalStateException e){throw new BusinessException(409,"支付已过期或关闭");}
    }
}
