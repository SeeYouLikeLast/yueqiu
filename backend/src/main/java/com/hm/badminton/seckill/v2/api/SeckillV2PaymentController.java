package com.hm.badminton.seckill.v2.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.hm.badminton.common.*;
import com.hm.badminton.seckill.v2.payment.*;
import com.hm.badminton.seckill.v2.service.SeckillV2QueryService;
import com.hm.badminton.utils.UserContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/seckill/v2")
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2PaymentController {
    private final SeckillV2PaymentService payments;private final SeckillV2ReconcileService reconcile;private final SeckillV2CloseService close;
    private final SeckillV2QueryService query;private final UserContext users;
    public SeckillV2PaymentController(SeckillV2PaymentService payments,SeckillV2ReconcileService reconcile,SeckillV2CloseService close,SeckillV2QueryService query,UserContext users){
        this.payments=payments;this.reconcile=reconcile;this.close=close;this.query=query;this.users=users;
    }
    @PostMapping("/orders/{orderId}/payments")
    public ResponseEntity<ApiResponse<?>> create(@PathVariable long orderId,@RequestBody JsonNode body){
        empty(body);var result=payments.createPayment(users.requireUserId(),orderId);
        return ResponseEntity.status("CREATING".equals(result.status())?HttpStatus.ACCEPTED:HttpStatus.OK).body(ApiResponse.ok(result));
    }
    @GetMapping("/payments/{paymentId}")
    public ApiResponse<?> get(@PathVariable long paymentId){return ApiResponse.ok(payments.getPayment(users.requireUserId(),paymentId));}
    @PostMapping("/payments/{paymentId}/reconcile")
    public ApiResponse<?> reconcile(@PathVariable long paymentId,@RequestBody JsonNode body){
        empty(body);return ApiResponse.ok(reconcile.reconcile(users.requireUserId(),paymentId));
    }
    @PostMapping("/orders/{orderId}/cancel")
    public ResponseEntity<ApiResponse<?>> cancel(@PathVariable long orderId,@RequestBody JsonNode body){
        empty(body);long user=users.requireUserId();String status=close.cancel(user,orderId);
        return ResponseEntity.status("CLOSING".equals(status)?HttpStatus.ACCEPTED:HttpStatus.OK).body(ApiResponse.ok(query.order(user,orderId)));
    }
    private static void empty(JsonNode body){if(body==null || !body.isObject() || !body.isEmpty())throw new BusinessException(422,"请求体必须为空对象");}
}
