package com.hm.badminton.seckill.v2.api;

import com.hm.badminton.common.*;
import com.hm.badminton.seckill.v2.payment.SeckillV2CallbackService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/internal/seckill/v2/payment-notifications")
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2PaymentCallbackController {
    private final SeckillV2CallbackService callbacks;
    public SeckillV2PaymentCallbackController(SeckillV2CallbackService callbacks){this.callbacks=callbacks;}
    @PostMapping public ApiResponse<?> notify(@RequestHeader("X-Pay-Key-Id") String keyId,
        @RequestHeader("X-Pay-Timestamp") String timestamp,@RequestHeader("X-Pay-Nonce") String nonce,
        @RequestHeader("X-Pay-Signature") String signature,@RequestBody byte[] rawBody){
        try {callbacks.notify(keyId,timestamp,nonce,signature,rawBody);return ApiResponse.ok(null);}
        catch(SecurityException e){throw new BusinessException(401,"支付通知验签失败");}
    }
}
