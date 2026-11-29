package com.hm.badminton.seckill.v2.payment;

import com.hm.badminton.common.BusinessException;
import com.hm.badminton.seckill.v2.model.OrderRow;
import com.hm.badminton.seckill.v2.model.V2States.*;
import com.hm.badminton.seckill.v2.support.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2PaymentService {
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.hm.badminton.seckill.v2.events.SeckillEventHub events;
    private void notifyChange(long user,String request,Long order){if(events!=null)events.changed(user,request,order==null?null:order.toString());}

    public record PaymentView(String paymentId,String orderId,String merchantPaymentNo,String amount,String currency,
        String status,String providerStatus,long expireAt,Long paidAt,boolean canConfirm,String cashierMode,long serverTime) {}
    private final JdbcTemplate jdbc; private final TransactionTemplate transaction; private final SeckillV2Clock clock;
    private final SeckillV2IdAllocator ids; private final MockPaymentService provider; private final SeckillV2MailTaskRepository mail;
    public SeckillV2PaymentService(JdbcTemplate jdbc,PlatformTransactionManager manager,SeckillV2Clock clock,
        SeckillV2IdAllocator ids,MockPaymentService provider,SeckillV2MailTaskRepository mail) {
        this.jdbc=jdbc;this.transaction=new TransactionTemplate(manager);this.clock=clock;this.ids=ids;this.provider=provider;this.mail=mail;
    }
    public PaymentView createPayment(long user,long orderId) {
        long id=ids.nextId();
        OrderRow order=transaction.execute(tx -> {
            OrderRow snapshot=order(orderId,false);if(snapshot==null || snapshot.getUserId()!=user) throw notFound();
            lockRequest(snapshot.getRequestId()); OrderRow o=order(orderId,true);
            if(o.getStatus()!=OrderState.WAIT_PAY || !clock.utcNow().isBefore(o.getPayExpireAt()))
                throw new BusinessException(409,"订单已不可付款");
            String no=SeckillV2Ids.paymentNo(o.getId());LocalDateTime now=clock.utcNow();
            jdbc.update("insert into seckill_payment_v2(id,order_id,merchant_payment_no,amount,currency,status,expire_at,created_at,updated_at) "+
                "values(?,?,?,?,?,'CREATING',?,?,?) on duplicate key update order_id=order_id",
                id,o.getId(),no,o.getAmount(),o.getCurrency(),o.getPayExpireAt(),now,now);
            return o;
        });
        // 1、模拟渠道是独立事实；调用发生在业务事务结束后，超时则保留 CREATING 查单恢复。
        try {
            var fact=provider.createOrGet(new MockPaymentService.CreateCommand(SeckillV2Ids.paymentNo(orderId),orderId,user,
                order.getAmount(),order.getCurrency(),SeckillV2Clock.toInstant(order.getPayExpireAt())));
            if("SUCCESS".equals(fact.status())) confirmTrusted(fact);
            else if("CLOSED".equals(fact.status())) {
                jdbc.update("update seckill_payment_v2 set status='CLOSED',updated_at=? where order_id=? and status in ('CREATING','WAITING')",
                    clock.utcNow(),orderId);
                return getPayment(user,paymentId(orderId));
            }
            else jdbc.update("update seckill_payment_v2 set status='WAITING',updated_at=? where order_id=? and status='CREATING'",clock.utcNow(),orderId);
        } catch(RuntimeException e) { /* recovery reads the same fixed merchant number */ }
        return getPayment(user,paymentId(orderId));
    }
    public PaymentView getPayment(long user,long paymentId) {
        List<PaymentView> rows=jdbc.query("select p.id,p.order_id,p.merchant_payment_no,p.amount,p.currency,p.status,p.expire_at,p.paid_at,o.user_id,o.status from seckill_payment_v2 p join seckill_order_v2 o on o.id=p.order_id where p.id=?",
            (rs,n)->{
                if(rs.getLong(9)!=user) throw notFound();
                LocalDateTime expire=rs.getObject(7,LocalDateTime.class),paid=rs.getObject(8,LocalDateTime.class);
                boolean can="WAIT_PAY".equals(rs.getString(10)) && clock.utcNow().isBefore(expire) && !"CLOSED".equals(rs.getString(6));
                return new PaymentView(Long.toString(rs.getLong(1)),Long.toString(rs.getLong(2)),rs.getString(3),
                    rs.getBigDecimal(4).toPlainString(),rs.getString(5),rs.getString(6),null,
                    SeckillV2Clock.toInstant(expire).toEpochMilli(),paid==null?null:SeckillV2Clock.toInstant(paid).toEpochMilli(),
                    can,"MOCK",clock.now().toEpochMilli());
            },paymentId);
        if(rows.isEmpty()) throw notFound();return rows.getFirst();
    }
    public PaymentView reconcile(long user,long paymentId) {
        PaymentView view=getPayment(user,paymentId);
        var fact=provider.query(view.merchantPaymentNo());
        if(fact!=null && "SUCCESS".equals(fact.status())) confirmTrusted(fact);
        // 5、显式查单纳入渠道 CLOSED；只关闭本地待支付快照，资源仍由有序 T-close 释放。
        else if(fact!=null && "CLOSED".equals(fact.status()))
            jdbc.update("update seckill_payment_v2 set status='CLOSED',updated_at=? where id=? and merchant_payment_no=? and status in ('CREATING','WAITING')",
                clock.utcNow(),paymentId,view.merchantPaymentNo());
        return getPayment(user,paymentId);
    }
    public String confirmTrusted(MockPaymentService.Fact offered) {
        if(offered==null || !"SUCCESS".equals(offered.status()) || offered.orderId()==null || offered.providerTradeNo()==null || offered.paidAt()==null)
            throw new IllegalArgumentException("unverified payment fact");
        // 2、只从独立支付事实读取成功状态；调用者传入的快照必须与当前渠道事实完全一致。
        var fact=provider.query(offered.merchantPaymentNo());
        if(fact==null || !"SUCCESS".equals(fact.status()) || !Objects.equals(fact.providerTradeNo(),offered.providerTradeNo()) ||
            !Objects.equals(fact.paidAt(),offered.paidAt()) || !Objects.equals(fact.amount(),offered.amount()) ||
            !Objects.equals(fact.currency(),offered.currency())) throw new IllegalStateException("provider fact conflict");
        long paymentId=ids.nextId(),mailId=ids.nextId(),refundId=ids.nextId();
        String outcome=transaction.execute(tx -> {
            OrderRow snapshot=order(fact.orderId(),false);if(snapshot==null) throw new IllegalStateException("order missing");
            lockRequest(snapshot.getRequestId()); OrderRow o=order(fact.orderId(),true);
            if(!Objects.equals(o.getUserId(),fact.userId()) || !Objects.equals(o.getAmount(),fact.amount()) ||
                !Objects.equals(o.getCurrency(),fact.currency()) || !SeckillV2Ids.paymentNo(o.getId()).equals(fact.merchantPaymentNo()))
                throw new IllegalStateException("payment identity mismatch");
            LocalDateTime now=clock.utcNow();
            if(o.getStatus()==OrderState.PAID) return "PAID";
            if(o.getStatus()==OrderState.CLOSED) {
                // 3、资源已经释放只能记录迟到收款并落唯一退款意图，不能复活订单/资格。
                upsertPayment(paymentId,o,fact,"SUCCESS",now,true);
                jdbc.update("insert into seckill_refund_v2(id,refund_no,order_id,merchant_payment_no,provider_trade_no,amount,reason,status,next_retry_at,created_at,updated_at) "+
                    "values(?,?,?,?,?,?,'LATE_PAYMENT','PENDING',?,?,?) on duplicate key update refund_no=refund_no",
                    refundId,"SKREF"+o.getId(),o.getId(),fact.merchantPaymentNo(),fact.providerTradeNo(),fact.amount(),now,now,now);
                return "CLOSED";
            }
            jdbc.queryForObject("select status from seckill_qualification_v2 where type=? and activity_id=? and user_id=? for update",String.class,o.getType(),o.getActivityId(),o.getUserId());
            jdbc.queryForObject("select locked_stock from seckill_stock_v2 where type=? and activity_id=? for update",Integer.class,o.getType(),o.getActivityId());
            String reservation=jdbc.queryForObject("select state from seckill_reservation_v2 where order_id=? for update",String.class,o.getId());
            if(!"HELD".equals(reservation)) throw new IllegalStateException("reservation not held");
            upsertPayment(paymentId,o,fact,"SUCCESS",now,false);
            // 4、资格→库存→预占/支付按共享锁序确认，任一 CAS 或邮件插入失败整笔回滚。
            require(jdbc.update("update seckill_qualification_v2 set status='PURCHASED',version=version+1,updated_at=? where type=? and activity_id=? and user_id=? and status='HELD' and owner_request_id=? and order_id=?",now,o.getType(),o.getActivityId(),o.getUserId(),o.getRequestId(),o.getId()));
            require(jdbc.update("update seckill_stock_v2 set locked_stock=locked_stock-1,sold_stock=sold_stock+1,version=version+1,updated_at=? where type=? and activity_id=? and locked_stock>0",now,o.getType(),o.getActivityId()));
            require(jdbc.update("update seckill_reservation_v2 set state='CONFIRMED',confirmed_at=?,updated_at=? where order_id=? and state='HELD'",now,now,o.getId()));
            require(jdbc.update("update seckill_order_v2 set status='PAID',paid_at=?,timeout_publish_state='DONE',version=version+1,updated_at=? where id=? and status in ('WAIT_PAY','CLOSING')",fact.paidAt(),now,o.getId()));
            require(jdbc.update("update seckill_request_v2 set redis_action='CONFIRM',redis_sync_state='PENDING',redis_next_retry_at=?,updated_at=? where request_id=? and status='ORDER_CREATED' and redis_action in ('NONE','CONFIRM')",now,now,o.getRequestId()));
            mail.createPaidTask(mailId,o,fact.paidAt(),now);
            notifyChange(o.getUserId(),o.getRequestId(),o.getId());
            return "PAID";
        });
        // 6、交易终态先提交再完成诊断，避免与 defer 的“诊断→订单”锁序反向；重放仍可修复诊断。
        jdbc.update("update seckill_recovery_task set status='DONE',next_run_at=null,updated_at=? where task_key=? and status='PENDING' "+
            "and exists(select 1 from seckill_order_v2 where id=? and status in ('PAID','CLOSED'))",clock.utcNow(),"timeout-publish:"+fact.orderId(),fact.orderId());
        return outcome;
    }
    private void upsertPayment(long id,OrderRow o,MockPaymentService.Fact fact,String status,LocalDateTime now,boolean closedOrder) {
        jdbc.update("insert into seckill_payment_v2(id,order_id,merchant_payment_no,provider_trade_no,amount,currency,status,expire_at,paid_at,last_callback_event_id,created_at,updated_at) "+
            "values(?,?,?,?,?,?,?,?,?,?,?,?) on duplicate key update order_id=order_id",id,o.getId(),fact.merchantPaymentNo(),
            fact.providerTradeNo(),fact.amount(),fact.currency(),status,o.getPayExpireAt(),fact.paidAt(),fact.callbackEventId(),now,now);
        require(jdbc.update("update seckill_payment_v2 set provider_trade_no=?,status='SUCCESS',paid_at=?,last_callback_event_id=?,updated_at=? "+
            "where order_id=? and merchant_payment_no=? and amount=? and currency=? and (status in ('CREATING','WAITING','SUCCESS') or (status='CLOSED' and ?=1)) and (provider_trade_no is null or provider_trade_no=?)",
            fact.providerTradeNo(),fact.paidAt(),fact.callbackEventId(),now,o.getId(),fact.merchantPaymentNo(),fact.amount(),fact.currency(),closedOrder?1:0,fact.providerTradeNo()));
    }
    private OrderRow order(long id,boolean lock) {
        List<OrderRow> rows=jdbc.query("select id,request_id,user_id,type,activity_id,order_no,product_snapshot,amount,currency,status,pay_expire_at from seckill_order_v2 where id=?"+(lock?" for update":""),
            (rs,n)->{var o=new OrderRow();o.setId(rs.getLong(1));o.setRequestId(rs.getString(2));o.setUserId(rs.getLong(3));o.setType(rs.getInt(4));o.setActivityId(rs.getLong(5));o.setOrderNo(rs.getString(6));o.setProductSnapshot(rs.getString(7));o.setAmount(rs.getBigDecimal(8));o.setCurrency(rs.getString(9));o.setStatus(OrderState.valueOf(rs.getString(10)));o.setPayExpireAt(rs.getObject(11,LocalDateTime.class));return o;},id);
        return rows.isEmpty()?null:rows.getFirst();
    }
    private void lockRequest(String requestId){jdbc.queryForObject("select status from seckill_request_v2 where request_id=? for update",String.class,requestId);}
    private long paymentId(long orderId){return jdbc.queryForObject("select id from seckill_payment_v2 where order_id=?",Long.class,orderId);}
    private static void require(int count){if(count!=1)throw new IllegalStateException("payment lifecycle CAS failed");}
    private static BusinessException notFound(){return new BusinessException(404,"支付单不存在");}
}
