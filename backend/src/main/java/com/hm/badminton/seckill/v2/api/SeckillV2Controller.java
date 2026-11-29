package com.hm.badminton.seckill.v2.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.hm.badminton.common.*;
import com.hm.badminton.seckill.v2.service.*;
import com.hm.badminton.utils.UserContext;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/seckill/v2")
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2Controller {
    private final SeckillV2AdmissionService admission; private final SeckillV2QueryService query;
    private final UserContext users;
    public SeckillV2Controller(SeckillV2AdmissionService a,SeckillV2QueryService q,UserContext u) {
        admission=a; query=q; users=u;
    }
    @GetMapping("/activities/{type}")
    public ApiResponse<?> activities(@PathVariable int type,@RequestParam(required=false) String sport,
        @RequestParam(required=false) Long categoryId) {
        // 仅返回公开活动资料；下单、订单查询和支付仍分别校验用户身份。
        return ApiResponse.ok(query.activities(type,sport,categoryId));
    }
    @PostMapping("/{type}/{activityId}/requests")
    public ResponseEntity<ApiResponse<?>> submit(@PathVariable int type,@PathVariable long activityId,@RequestBody JsonNode body) {
        long user=users.requireUserId();
        if(body==null || !body.isObject() || body.size()!=1 || !body.path("requestId").isTextual())
            throw new BusinessException(422,"只允许 requestId 字符串");
        String requestId=body.path("requestId").asText();
        try {if(!UUID.fromString(requestId).toString().equals(requestId))throw new IllegalArgumentException();}
        catch(Exception e){throw new BusinessException(422,"requestId 必须是 UUID");}
        var result=admission.submit(user,type,activityId,requestId);
        HttpStatus status=switch(result.state()) {
            case "QUEUING","CONFIRMING" -> HttpStatus.ACCEPTED; default -> HttpStatus.OK;
        };
        return ResponseEntity.status(status).body(ApiResponse.ok(result));
    }
    @GetMapping("/{type}/{activityId}/requests/{requestId}")
    public ApiResponse<?> request(@PathVariable int type,@PathVariable long activityId,@PathVariable String requestId) {
        return ApiResponse.ok(query.request(users.requireUserId(),type,activityId,requestId));
    }
    @GetMapping("/orders")
    public ApiResponse<?> orders(@RequestParam int type,@RequestParam(defaultValue="1") int page,
        @RequestParam(defaultValue="20") int size) {
        return ApiResponse.ok(query.orders(users.requireUserId(),type,page,size));
    }
    @GetMapping("/orders/{orderId}")
    public ApiResponse<?> order(@PathVariable long orderId) {
        return ApiResponse.ok(query.order(users.requireUserId(),orderId));
    }
}
