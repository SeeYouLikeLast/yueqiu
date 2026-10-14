package com.hm.badminton.seckill.v2.payment;

import com.hm.badminton.seckill.v2.support.SeckillV2Clock;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** The mock provider commits independently of the trade/order transaction. */
@Service
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class MockPaymentService {
    public record CreateCommand(String merchantPaymentNo,long orderId,long userId,BigDecimal amount,String currency,Instant expireAt) {}
    public record Fact(String merchantPaymentNo,Long orderId,Long userId,BigDecimal amount,String currency,
                       String status,String providerTradeNo,LocalDateTime paidAt,LocalDateTime expireAt,String callbackEventId) {}
    public record Refund(String refundNo,String merchantPaymentNo,BigDecimal amount,String status) {}
    private final JdbcTemplate jdbc; private final TransactionTemplate independent; private final SeckillV2Clock clock;
    private final String databaseUtcExpression;
    public MockPaymentService(JdbcTemplate jdbc,PlatformTransactionManager manager,SeckillV2Clock clock) {
        this.jdbc=jdbc;this.clock=clock;this.independent=new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try(var connection=jdbc.getDataSource().getConnection()) {
            databaseUtcExpression=connection.getMetaData().getDatabaseProductName().equalsIgnoreCase("MySQL")?
                "UTC_TIMESTAMP(3)":"CURRENT_TIMESTAMP(3)";
        } catch(java.sql.SQLException e) {throw new IllegalStateException("cannot determine provider DB clock",e);}
    }
    public Fact createOrGet(CreateCommand command) {
        if(command.orderId()<=0 || command.userId()<=0 || command.amount()==null || command.amount().signum()<0 ||
            !"CNY".equals(command.currency()) || !command.merchantPaymentNo().equals("SKPAY"+command.orderId()))
            throw new IllegalArgumentException("invalid mock payment command");
        return independent.execute(tx -> {
            LocalDateTime now=clock.utcNow();
            // 1、固定商户号上插入事实并锁定；已有 CLOSED 墓碑禁止被新建单覆盖。
            jdbc.update("insert into mock_payment_v2(merchant_payment_no,order_id,user_id,amount,currency,expire_at,status,created_at,updated_at) "+
                "values(?,?,?,?,?,?,'CREATED',?,?) on duplicate key update merchant_payment_no=merchant_payment_no",
                command.merchantPaymentNo(),command.orderId(),command.userId(),command.amount(),command.currency(),
                SeckillV2Clock.toUtc(command.expireAt()),now,now);
            Fact fact=read(command.merchantPaymentNo(),true);
            if(!"CLOSED".equals(fact.status()) && (!Objects.equals(fact.orderId(),command.orderId()) ||
                !Objects.equals(fact.userId(),command.userId()) || fact.amount().compareTo(command.amount())!=0 ||
                !Objects.equals(fact.currency(),command.currency()) ||
                !Objects.equals(fact.expireAt(),SeckillV2Clock.toUtc(command.expireAt()))))
                throw new IllegalStateException("merchant payment identity conflict");
            return fact;
        });
    }
    public Fact confirm(long userId,String merchantNo,String attemptId) {
        UUID.fromString(attemptId);
        return independent.execute(tx -> {
            Fact fact=read(merchantNo,true);
            if(fact==null || !Objects.equals(fact.userId(),userId)) throw new IllegalArgumentException("payment not found");
            if("SUCCESS".equals(fact.status())) return fact;
            // 2、取行锁后读取数据库 UTC 时间；等待锁不能把过期付款带进成功分支。
            LocalDateTime decisionAt=jdbc.queryForObject("select "+databaseUtcExpression,LocalDateTime.class);
            if(!"CREATED".equals(fact.status()) || !decisionAt.isBefore(fact.expireAt()))
                throw new IllegalStateException("payment expired or closed");
            String trade="SKTRADE"+UUID.randomUUID().toString().replace("-","");
            String event="mock-paid:"+merchantNo;
            // 3、成功事实和待通知状态同事务提交；SQL 再用数据库 UTC 时间守住截止边界。
            if(jdbc.update("update mock_payment_v2 set status='SUCCESS',provider_trade_no=?,paid_at=?,callback_event_id=?,"+
                "notify_state='PENDING',next_notify_at=?,updated_at=? where merchant_payment_no=? and status='CREATED' and expire_at>"+databaseUtcExpression,
                trade,decisionAt,event,clock.utcNow(),clock.utcNow(),merchantNo)!=1)
                throw new IllegalStateException("payment state changed");
            return read(merchantNo,false);
        });
    }
    public Fact query(String merchantNo) {return read(merchantNo,false);}
    public Fact closeOrSeal(String merchantNo) {
        return independent.execute(tx -> {
            LocalDateTime now=clock.utcNow();
            // 4、无支付单也写关闭墓碑，阻止迟到的 createOrGet 重新打开支付权利。
            jdbc.update("insert into mock_payment_v2(merchant_payment_no,status,closed_at,created_at,updated_at) "+
                "values(?,'CLOSED',?,?,?) on duplicate key update merchant_payment_no=merchant_payment_no",merchantNo,now,now,now);
            Fact fact=read(merchantNo,true);
            if("CREATED".equals(fact.status())) {
                jdbc.update("update mock_payment_v2 set status='CLOSED',closed_at=?,updated_at=? where merchant_payment_no=? and status='CREATED'",now,now,merchantNo);
                fact=read(merchantNo,false);
            }
            return fact;
        });
    }
    public Refund refund(String refundNo,String merchantNo) {
        return independent.execute(tx -> {
            Fact fact=read(merchantNo,true);
            if(fact==null || !"SUCCESS".equals(fact.status())) throw new IllegalStateException("payment not successful");
            LocalDateTime now=clock.utcNow();
            // 5、退款号唯一，重复请求读取已提交结果；任何金额冲突都拒绝复用。
            jdbc.update("insert into mock_refund_v2(refund_no,merchant_payment_no,amount,status,refunded_at,created_at,updated_at) "+
                "values(?,?,?,'SUCCESS',?,?,?) on duplicate key update refund_no=refund_no",refundNo,merchantNo,fact.amount(),now,now,now);
            Refund refund=jdbc.queryForObject("select refund_no,merchant_payment_no,amount,status from mock_refund_v2 where refund_no=? for update",
                (rs,n)->new Refund(rs.getString(1),rs.getString(2),rs.getBigDecimal(3),rs.getString(4)),refundNo);
            if(!Objects.equals(refund.merchantPaymentNo(),merchantNo) || refund.amount().compareTo(fact.amount())!=0)
                throw new IllegalStateException("refund identity conflict");
            return refund;
        });
    }
    private Fact read(String merchantNo,boolean lock) {
        List<Fact> rows=jdbc.query("select merchant_payment_no,order_id,user_id,amount,currency,status,provider_trade_no,paid_at,expire_at,callback_event_id "+
                "from mock_payment_v2 where merchant_payment_no=?"+(lock?" for update":""),
            (rs,n)->new Fact(rs.getString(1),(Long)rs.getObject(2),(Long)rs.getObject(3),rs.getBigDecimal(4),rs.getString(5),
                rs.getString(6),rs.getString(7),rs.getObject(8,LocalDateTime.class),
                rs.getObject(9,LocalDateTime.class),rs.getString(10)),merchantNo);
        return rows.isEmpty()?null:rows.getFirst();
    }
}
