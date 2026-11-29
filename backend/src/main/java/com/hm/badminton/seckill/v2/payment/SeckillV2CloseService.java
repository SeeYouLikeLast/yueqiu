package com.hm.badminton.seckill.v2.payment;

import com.hm.badminton.common.BusinessException;
import com.hm.badminton.seckill.v2.support.*;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2CloseService {
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.hm.badminton.seckill.v2.events.SeckillEventHub events;
    private void notifyChange(long user,String request,Long order){if(events!=null)events.changed(user,request,order==null?null:order.toString());}

    private record Order(long id,String requestId,long userId,int type,long activityId,String status,LocalDateTime expireAt,String reason) {}
    private final JdbcTemplate jdbc;private final TransactionTemplate transaction;private final SeckillV2Clock clock;
    private final SeckillV2IdAllocator ids;private final MockPaymentService provider;private final SeckillV2PaymentService payments;
    private final SeckillV2RecoveryLedger recovery;
    public SeckillV2CloseService(JdbcTemplate jdbc,PlatformTransactionManager manager,SeckillV2Clock clock,
        SeckillV2IdAllocator ids,MockPaymentService provider,SeckillV2PaymentService payments,SeckillV2RecoveryLedger recovery){
        this.jdbc=jdbc;this.transaction=new TransactionTemplate(manager);this.clock=clock;this.ids=ids;this.provider=provider;this.payments=payments;this.recovery=recovery;
    }
    public String cancel(long user,long orderId) {
        Order o=order(orderId,false);if(o==null || o.userId()!=user) throw new BusinessException(404,"订单不存在");
        return close(orderId,clock.now(),"USER_CANCEL",true);
    }
    public String closeExpiredOrder(long orderId,Instant at) {return close(orderId,at,"TIMEOUT",false);}
    private String close(long orderId,Instant at,String reason,boolean cancel) {
        String prepared=transaction.execute(tx -> {
            Order snapshot=order(orderId,false);if(snapshot==null) return "MISSING";
            lockRequest(snapshot.requestId());Order o=order(orderId,true);
            if("PAID".equals(o.status()) || "CLOSED".equals(o.status())) return o.status();
            if(!cancel && !"CLOSING".equals(o.status()) && at.isBefore(SeckillV2Clock.toInstant(o.expireAt()))) return "WAIT_PAY";
            if("WAIT_PAY".equals(o.status())) {
                if(jdbc.update("update seckill_order_v2 set status='CLOSING',close_reason=?,close_next_retry_at=?,version=version+1,updated_at=? where id=? and status='WAIT_PAY'",
                    reason,clock.utcNow(),clock.utcNow(),orderId)!=1)throw new IllegalStateException("close preparation CAS failed");
            }
            notifyChange(o.userId(),o.requestId(),orderId);
            return "CLOSING";
        });
        if(!"CLOSING".equals(prepared))return prepared;
        MockPaymentService.Fact fact;
        try {
            // 1、支付端查关必须在短事务提交之后；任何未知结果保留 CLOSING 和所有资源。
            fact=provider.closeOrSeal(SeckillV2Ids.paymentNo(orderId));
        } catch(RuntimeException e) {defer(orderId,"PROVIDER_CLOSE_UNKNOWN");return "CLOSING";}
        if(fact==null){defer(orderId,"PROVIDER_CLOSE_UNKNOWN");return "CLOSING";}
        if("SUCCESS".equals(fact.status()))return payments.confirmTrusted(fact);
        if(!"CLOSED".equals(fact.status())){defer(orderId,"PROVIDER_CLOSE_UNKNOWN");return "CLOSING";}
        long paymentId=ids.nextId();
        String outcome=transaction.execute(tx -> {
            Order snapshot=order(orderId,false);if(snapshot==null)throw new IllegalStateException("close order vanished");
            lockRequest(snapshot.requestId());Order o=order(orderId,true);
            if("CLOSED".equals(o.status()) || "PAID".equals(o.status()))return o.status();
            if(!"CLOSING".equals(o.status()))throw new IllegalStateException("close state changed");
            LocalDateTime now=clock.utcNow();
            jdbc.queryForObject("select status from seckill_qualification_v2 where type=? and activity_id=? and user_id=? for update",String.class,o.type(),o.activityId(),o.userId());
            jdbc.queryForObject("select locked_stock from seckill_stock_v2 where type=? and activity_id=? for update",Integer.class,o.type(),o.activityId());
            String held=jdbc.queryForObject("select state from seckill_reservation_v2 where order_id=? for update",String.class,orderId);
            if(!"HELD".equals(held))throw new IllegalStateException("close reservation not held");
            // 2、只有渠道已关闭的确定事实能释放，资格 owner 条件阻止旧单删除新占用。
            require(jdbc.update("update seckill_qualification_v2 set status='FREE',owner_request_id=null,order_id=null,version=version+1,updated_at=? where type=? and activity_id=? and user_id=? and status='HELD' and owner_request_id=? and order_id=?",
                now,o.type(),o.activityId(),o.userId(),o.requestId(),orderId));
            require(jdbc.update("update seckill_stock_v2 set locked_stock=locked_stock-1,available_stock=available_stock+1,version=version+1,updated_at=? where type=? and activity_id=? and locked_stock>0",now,o.type(),o.activityId()));
            require(jdbc.update("update seckill_reservation_v2 set state='RELEASED',released_at=?,updated_at=? where order_id=? and state='HELD'",now,now,orderId));
            jdbc.update("insert into seckill_payment_v2(id,order_id,merchant_payment_no,amount,currency,status,expire_at,created_at,updated_at) "+
                "select ?,id,concat('SKPAY',id),amount,currency,'CLOSED',pay_expire_at,?,? from seckill_order_v2 where id=? "+
                "on duplicate key update order_id=order_id",paymentId,now,now,orderId);
            require(jdbc.update("update seckill_payment_v2 set status='CLOSED',updated_at=? where order_id=? and status in ('CREATING','WAITING','CLOSED')",now,orderId));
            require(jdbc.update("update seckill_order_v2 set status='CLOSED',closed_at=?,timeout_publish_state='DONE',close_next_retry_at=null,version=version+1,updated_at=? where id=? and status='CLOSING'",now,now,orderId));
            require(jdbc.update("update seckill_request_v2 set redis_action='RELEASE',redis_sync_state='PENDING',redis_next_retry_at=?,updated_at=? where request_id=? and status='ORDER_CREATED' and redis_action in ('NONE','RELEASE')",now,now,o.requestId()));
            notifyChange(o.userId(),o.requestId(),orderId);
            return "CLOSED";
        });
        recovery.resolved("timeout-close:"+orderId);
        // 3、终态提交后才完成发布诊断，不在交易持锁期间反向获取诊断锁。
        recovery.resolved("timeout-publish:"+orderId);
        return outcome;
    }
    private void defer(long orderId,String errorCode) {
        recovery.defer("timeout-close:"+orderId,"TIMEOUT",Long.toString(orderId),"CLOSING",errorCode,next->{
            if(jdbc.update("update seckill_order_v2 set close_next_retry_at=?,timeout_next_publish_at=?,updated_at=? where id=? and status='CLOSING'",
                next,next,clock.utcNow(),orderId)!=1)throw new IllegalStateException("close recovery state changed");
        });
    }
    private Order order(long id,boolean lock) {
        List<Order> rows=jdbc.query("select id,request_id,user_id,type,activity_id,status,pay_expire_at,close_reason from seckill_order_v2 where id=?"+(lock?" for update":""),
            (rs,n)->new Order(rs.getLong(1),rs.getString(2),rs.getLong(3),rs.getInt(4),rs.getLong(5),rs.getString(6),rs.getObject(7,LocalDateTime.class),rs.getString(8)),id);
        return rows.isEmpty()?null:rows.getFirst();
    }
    private void lockRequest(String requestId){jdbc.queryForObject("select status from seckill_request_v2 where request_id=? for update",String.class,requestId);}
    private static void require(int count){if(count!=1)throw new IllegalStateException("close lifecycle CAS failed");}
}
