package com.hm.badminton.seckill.v2.service;
import com.hm.badminton.config.SeckillV2Properties;
import com.hm.badminton.seckill.v2.mapper.*;
import com.hm.badminton.seckill.v2.model.*;
import com.hm.badminton.seckill.v2.model.V2States.*;
import com.hm.badminton.seckill.v2.mq.CreateOrderMessage;
import com.hm.badminton.seckill.v2.support.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
@Service
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2OrderService {
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.hm.badminton.seckill.v2.events.SeckillEventHub events;
    private void notifyChange(long user,String request,Long order){if(events!=null)events.changed(user,request,order==null?null:order.toString());}

    public static class IdentityConflict extends IllegalArgumentException { public IdentityConflict(){super("request identity conflict");} }
    public record CreateResult(String outcome,Long orderId,String reasonCode) {}
    private final SeckillRequestMapper requests; private final SeckillQualificationMapper qualifications;
    private final SeckillStockMapper stocks; private final SeckillOrderV2Mapper orders;
    private final SeckillReservationMapper reservations; private final SeckillActivityV2Mapper activities;
    private final SeckillV2Clock clock; private final SeckillV2Properties config;
    public SeckillV2OrderService(SeckillRequestMapper r,SeckillQualificationMapper q,SeckillStockMapper s,
        SeckillOrderV2Mapper o,SeckillReservationMapper v,SeckillActivityV2Mapper a,SeckillV2Clock c,SeckillV2Properties p) {
        requests=r; qualifications=q; stocks=s; orders=o; reservations=v; activities=a; clock=c; config=p;
    }
    private RequestRow decision(CreateOrderMessage m) {
        var row=new RequestRow(); row.setRequestId(m.requestId()); row.setUserId(Long.valueOf(m.userId()));
        row.setType(m.type()); row.setActivityId(Long.valueOf(m.activityId())); row.setPayloadHash(m.payloadHash());
        row.setStatus(RequestState.RECEIVED); row.setAdmittedAt(SeckillV2Clock.toUtc(Instant.ofEpochMilli(m.admittedAt())));
        row.setAdmissionExpireAt(SeckillV2Clock.toUtc(Instant.ofEpochMilli(m.admissionExpireAt())));
        row.setRedisEpoch(m.epoch()); row.setCreatedAt(clock.utcNow()); row.setUpdatedAt(row.getCreatedAt());
        // 1、建单与超时关闭都先插入再锁定同一全局请求行；不能用快照查询缺失推断可释放。
        requests.insertDecisionIfAbsent(row); var existing=requests.selectForUpdate(m.requestId());
        if(existing==null || !Objects.equals(existing.getUserId(),row.getUserId()) ||
           !Objects.equals(existing.getType(),row.getType()) || !Objects.equals(existing.getActivityId(),row.getActivityId()) ||
           !Objects.equals(existing.getPayloadHash(),row.getPayloadHash()) || !Objects.equals(existing.getRedisEpoch(),row.getRedisEpoch()) ||
           !Objects.equals(existing.getAdmittedAt(),row.getAdmittedAt()) || !Objects.equals(existing.getAdmissionExpireAt(),row.getAdmissionExpireAt())) throw new IdentityConflict();
        return existing;
    }
    private CreateResult existing(RequestRow r,CreateOrderMessage m) {
        if(r.getStatus()==RequestState.ORDER_CREATED) {
            OrderRow o=orders.selectByRequestId(m.requestId());
            if(o==null || !Objects.equals(o.getId(),Long.valueOf(m.orderId())) ||
               !Objects.equals(o.getProductId(),Long.valueOf(m.productId())) ||
               !Objects.equals(o.getInventoryId(),m.inventoryId()==null?null:Long.valueOf(m.inventoryId())) ||
               o.getAmount().compareTo(new BigDecimal(m.amount()))!=0) throw new IdentityConflict();
            return new CreateResult("EXISTING",o.getId(),null);
        }
        return new CreateResult("REJECTED",null,r.getReasonCode());
    }
    private CreateResult reject(RequestRow r,CreateOrderMessage m,String reason,RequestState state) {
        if(requests.markTerminal(r.getRequestId(),RequestState.RECEIVED,state,reason,clock.utcNow())!=1 ||
           requests.scheduleRedisSync(r.getRequestId(),m.epoch(),RedisAction.RELEASE,clock.utcNow())!=1) throw new IllegalStateException("request CAS failed");
        notifyChange(r.getUserId(),r.getRequestId(),null);
        return new CreateResult("REJECTED",null,reason);
    }
    @Transactional public CreateResult abortRequest(CreateOrderMessage m,String reason) {
        RequestRow r=decision(m); if(r.getStatus()!=RequestState.RECEIVED) return existing(r,m);
        // 2、墓碑提交后才由事务外恢复释放 Redis；已经提交订单的请求绝不能走 T-abort。
        return reject(r,m,reason,RequestState.CLOSED);
    }
    @Transactional public CreateResult createPendingOrder(CreateOrderMessage m) {
        RequestRow r=decision(m); if(r.getStatus()!=RequestState.RECEIVED) return existing(r,m);
        if(clock.now().toEpochMilli()>=m.admissionExpireAt()) return reject(r,m,"QUEUE_TIMEOUT",RequestState.CLOSED);
        long activity=Long.parseLong(m.activityId()),user=Long.parseLong(m.userId()),id=Long.parseLong(m.orderId());
        // 3、统一锁序为请求→资格→库存；旧 epoch 本身不否定可靠凭证。
        ActivityRow a=activities.select(m.type(),activity);
        if(a==null || a.getStatus()!=1 || (m.type()==1 && (a.getServiceDate()==null || a.getStartTime()==null || a.getEndTime()==null)) ||
           !Objects.equals(a.getProductId(),Long.valueOf(m.productId())) ||
           !Objects.equals(a.getInventoryId(),m.inventoryId()==null?null:Long.valueOf(m.inventoryId())) ||
           a.getSeckillPrice().compareTo(new BigDecimal(m.amount()))!=0 ||
           m.admittedAt()<epoch(a.getStartAt()) || m.admittedAt()>=epoch(a.getEndAt()))
            return reject(r,m,"ACTIVITY_UNAVAILABLE",RequestState.FAILED);
        qualifications.insertFreeIfAbsent(m.type(),activity,user,clock.utcNow());
        QualificationRow q=qualifications.selectForUpdate(m.type(),activity,user);
        if(q.getStatus()!=QualificationState.FREE) return reject(r,m,"EXISTING_OWNER",RequestState.FAILED);
        // 4、数据库库存池是最终额度；取得资格锁后才锁库存，避免跨流程反向等待。
        StockRow stock=stocks.selectForUpdate(m.type(),activity);
        if(stock==null || stock.getStatus()!=ActivityState.OPEN ||
           !Objects.equals(stock.getProductId(),Long.valueOf(m.productId())) ||
           !Objects.equals(stock.getInventoryId(),m.inventoryId()==null?null:Long.valueOf(m.inventoryId())) ||
           !Objects.equals(a.getProductId(),stock.getProductId()) || !Objects.equals(a.getInventoryId(),stock.getInventoryId()))
            return reject(r,m,"ACTIVITY_UNAVAILABLE",RequestState.FAILED);
        if(stock.getAvailableStock()==0) return reject(r,m,"SOLD_OUT",RequestState.FAILED);
        var now=clock.utcNow(); var order=new OrderRow();
        order.setId(id); order.setRequestId(m.requestId()); order.setOrderNo(SeckillV2Ids.orderNo(id));
        order.setType(m.type()); order.setActivityId(activity); order.setUserId(user); order.setProductId(stock.getProductId());
        order.setInventoryId(stock.getInventoryId()); order.setQuantity(1); order.setAmount(new BigDecimal(m.amount())); order.setCurrency("CNY");
        // 5、T-create 冻结可空封面及场次；历史订单读取快照，目录/场次后续修改不能改写售出事实。
        var snapshot=new LinkedHashMap<String,Object>();
        snapshot.put("productName",a.getProductName()); snapshot.put("coverUrl",a.getCoverUrl());
        if(m.type()==1) {
            snapshot.put("serviceDate",a.getServiceDate().toString());
            snapshot.put("startTime",a.getStartTime().toString()); snapshot.put("endTime",a.getEndTime().toString());
        }
        try {order.setProductSnapshot(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(snapshot));}
        catch(Exception e){throw new IllegalStateException(e);}
        order.setStatus(OrderState.WAIT_PAY); order.setPayExpireAt(now.plusMinutes(config.getPayTimeoutMinutes()));
        long jitter=java.util.concurrent.ThreadLocalRandom.current().nextLong(config.getCloseJitterMaxSeconds()*1000L+1);
        order.setCloseCheckAt(order.getPayExpireAt().plusNanos(jitter*1000000));
        order.setTimeoutEventId(SeckillV2Ids.timeoutEvent(id)); order.setCreatedAt(now); order.setUpdatedAt(now);
        // 5、资格、A→L、订单、reservation 和 MQ2 PENDING 在一个事务提交；不再次扣普通库存。
        if(qualifications.occupyIfFree(m.type(),activity,user,m.requestId(),id,now)!=1 ||
           stocks.reserveIfAvailable(m.type(),activity,now)!=1 || orders.insert(order)!=1 ||
           reservations.insertHeld(id,m.requestId(),m.type(),activity,now)!=1 || requests.markOrderCreated(m.requestId(),id,now)!=1)
            throw new IllegalStateException("create invariant CAS failed");
        notifyChange(user,m.requestId(),id);
        return new CreateResult("CREATED",id,null);
    }
    public static long epoch(LocalDateTime legacyTime) {return legacyTime.atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();}
}
