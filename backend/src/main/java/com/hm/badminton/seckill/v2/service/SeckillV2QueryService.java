package com.hm.badminton.seckill.v2.service;

import com.hm.badminton.common.BusinessException;
import com.hm.badminton.common.PageResult;
import com.hm.badminton.seckill.v2.mapper.*;
import com.hm.badminton.seckill.v2.model.*;
import com.hm.badminton.seckill.v2.redis.SeckillV2RedisGateway;
import com.hm.badminton.seckill.v2.support.SeckillV2Clock;
import java.time.*;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;

@Service
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2QueryService {
    public record ActivityVO(String activityId,int type,String productId,String inventoryId,String productName,String coverUrl,
        String seckillPrice,long startAt,long endAt,int flowVersion,boolean purchasable,String serviceDate,String startTime,String endTime) {}
    public record RequestVO(String requestId,int type,String activityId,String state,String orderId,String reasonCode,
        long admissionExpireAt,int pollAfterMs,long serverTime,boolean releasePending) {}
    public record OrderVO(String orderId,String orderNo,String requestId,int type,String activityId,String productId,
        String inventoryId,String productName,int quantity,String amount,String currency,String status,long payExpireAt,
        Long paidAt,Long closedAt,String closeReason,boolean canPay,String paymentId,String paymentStatus,
        String refundStatus,String emailStatus,boolean releasePending,long createdAt,long serverTime) {}
    private final SeckillActivityV2Mapper activities; private final SeckillStockMapper stocks;
    private final SeckillRequestMapper requests; private final SeckillOrderV2Mapper orders;
    private final SeckillV2RedisGateway redis; private final SeckillV2Clock clock; private final SeckillV2OrderStateReader stateReader;
    public SeckillV2QueryService(SeckillActivityV2Mapper a,SeckillStockMapper s,SeckillRequestMapper r,
        SeckillOrderV2Mapper o,SeckillV2RedisGateway g,SeckillV2Clock c) {
        this(a,s,r,o,g,c,null);
    }
    @Autowired public SeckillV2QueryService(SeckillActivityV2Mapper a,SeckillStockMapper s,SeckillRequestMapper r,
        SeckillOrderV2Mapper o,SeckillV2RedisGateway g,SeckillV2Clock c,SeckillV2OrderStateReader stateReader) {
        activities=a; stocks=s; requests=r; orders=o; redis=g; clock=c;this.stateReader=stateReader;
    }
    public List<ActivityVO> activities(int type,String sport,Long categoryId) {
        if(type!=1 && type!=2) throw new BusinessException(422,"活动类型错误");
        List<ActivityVO> result=new ArrayList<>();
        for(ActivityRow a:activities.list(type,sport,categoryId,100)) {
            StockRow s=stocks.select(type,a.getActivityId());
            boolean open=s!=null && s.getStatus()==V2States.ActivityState.OPEN && s.getAvailableStock()>0 &&
                clock.now().toEpochMilli()>=SeckillV2OrderService.epoch(a.getStartAt()) &&
                clock.now().toEpochMilli()<SeckillV2OrderService.epoch(a.getEndAt());
            if(open) {
                try {
                    var gate=redis.gate(type,a.getActivityId());
                    open=gate!=null && "OPEN".equals(gate.state()) && gate.epoch()==s.getCacheEpoch() &&
                        a.getProductId().toString().equals(gate.productId()) &&
                        Objects.equals(a.getInventoryId()==null?"":a.getInventoryId().toString(),gate.inventoryId()) &&
                        a.getSeckillPrice().toPlainString().equals(gate.price());
                } catch(Exception e) {open=false;}
            }
            result.add(new ActivityVO(a.getActivityId().toString(),type,a.getProductId().toString(),
                string(a.getInventoryId()),a.getProductName(),a.getCoverUrl(),a.getSeckillPrice().toPlainString(),
                SeckillV2OrderService.epoch(a.getStartAt()),SeckillV2OrderService.epoch(a.getEndAt()),2,open,
                a.getServiceDate()==null?null:a.getServiceDate().toString(),
                a.getStartTime()==null?null:a.getStartTime().toString(),
                a.getEndTime()==null?null:a.getEndTime().toString()));
        }
        return result;
    }
    public RequestVO request(long user,int type,long activity,String id) {
        RequestRow row=requests.select(id);
        if(row!=null) {
            if(!Objects.equals(row.getUserId(),user) || row.getType()!=type || row.getActivityId()!=activity)
                throw new BusinessException(404,"请求不存在");
            String state=switch(row.getStatus()) {
                case ORDER_CREATED -> "ORDER_CREATED"; case FAILED -> "FAILED"; case CLOSED -> "CLOSED"; default -> "CONFIRMING";
            };
            return new RequestVO(id,type,Long.toString(activity),state,
                row.getStatus()==V2States.RequestState.ORDER_CREATED?string(row.getOrderId()):null,
                row.getReasonCode(),SeckillV2Clock.toInstant(row.getAdmissionExpireAt()).toEpochMilli(),1000,
                clock.now().toEpochMilli(),row.getRedisSyncState()==V2States.RedisSyncState.PENDING &&
                row.getRedisAction()==V2States.RedisAction.RELEASE);
        }
        StockRow stock=stocks.select(type,activity);
        if(stock==null) throw new BusinessException(404,"请求不存在");
        var receipt=redis.read(type,activity,stock.getCacheEpoch(),id);
        if(receipt==null || !receipt.message().userId().equals(Long.toString(user)))
            throw new BusinessException(404,"请求不存在");
        return receipt(receipt.message(),"PUBLISHED".equals(receipt.state())?"QUEUING":"CONFIRMING");
    }
    public RequestVO receipt(com.hm.badminton.seckill.v2.mq.CreateOrderMessage m,String state) {
        return new RequestVO(m.requestId(),m.type(),m.activityId(),state,null,null,m.admissionExpireAt(),1000,
            clock.now().toEpochMilli(),false);
    }
    public OrderVO order(long user,long id) {
        OrderRow o=orders.selectById(id);
        if(o==null || !Objects.equals(o.getUserId(),user)) throw new BusinessException(404,"订单不存在");
        return order(o);
    }
    public PageResult<OrderVO> orders(long user,int type,int page,int size) {
        if((type!=1 && type!=2) || page<1 || size<1 || size>100) throw new BusinessException(422,"分页参数错误");
        List<OrderVO> list=orders.listByUser(user,type,size,(page-1)*size).stream().map(this::order).toList();
        return new PageResult<>(list,orders.countByUser(user,type),page,size);
    }
    private OrderVO order(OrderRow o) {
        var state=stateReader==null?new SeckillV2OrderStateReader.State(null,null,null,"NOT_CREATED",false):stateReader.read(o.getId());
        String name="";
        try {name=new com.fasterxml.jackson.databind.ObjectMapper().readTree(o.getProductSnapshot()).path("productName").asText("");}
        catch(Exception ignored) {}
        return new OrderVO(string(o.getId()),o.getOrderNo(),o.getRequestId(),o.getType(),string(o.getActivityId()),
            string(o.getProductId()),string(o.getInventoryId()),name,1,o.getAmount().toPlainString(),o.getCurrency(),
            o.getStatus().name(),millis(o.getPayExpireAt()),nullable(o.getPaidAt()),nullable(o.getClosedAt()),
            o.getCloseReason(),o.getStatus()==V2States.OrderState.WAIT_PAY && clock.now().toEpochMilli()<millis(o.getPayExpireAt()) &&
                !"CLOSED".equals(state.paymentStatus()),
            state.paymentId(),state.paymentStatus(),state.refundStatus(),state.emailStatus(),state.releasePending(),millis(o.getCreatedAt()),clock.now().toEpochMilli());
    }
    private static String string(Long value){return value==null?null:value.toString();}
    private static long millis(LocalDateTime value){return SeckillV2Clock.toInstant(value).toEpochMilli();}
    private static Long nullable(LocalDateTime value){return value==null?null:millis(value);}
}
