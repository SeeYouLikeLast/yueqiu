package com.hm.badminton.seckill.v2.payment;

import com.hm.badminton.seckill.v2.support.SeckillV2Clock;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2PaymentRecoveryService {
    private record Due(long id,long orderId,long userId,String no,BigDecimal amount,String currency,LocalDateTime expireAt,int attempts){}
    private final JdbcTemplate jdbc;private final SeckillV2Clock clock;private final MockPaymentService provider;
    private final SeckillV2PaymentService payments;
    public SeckillV2PaymentRecoveryService(JdbcTemplate jdbc,SeckillV2Clock clock,MockPaymentService provider,SeckillV2PaymentService payments){
        this.jdbc=jdbc;this.clock=clock;this.provider=provider;this.payments=payments;
    }
    @Scheduled(fixedDelayString="${hm.seckill-v2.recovery-scan-millis:5000}")
    public void scheduled(){recoverDue(100);}
    public void recoverDue(int limit){
        LocalDateTime now=clock.utcNow();
        List<Due> due=jdbc.query("select p.id,p.order_id,o.user_id,p.merchant_payment_no,p.amount,p.currency,p.expire_at,p.reconcile_attempts "+
            "from seckill_payment_v2 p join seckill_order_v2 o on o.id=p.order_id where p.status in ('CREATING','WAITING') "+
            "and o.status in ('WAIT_PAY','CLOSING') and (p.reconcile_next_at is null or p.reconcile_next_at<=?) "+
            "and (p.lease_until is null or p.lease_until<=?) order by p.id limit ?",
            (rs,n)->new Due(rs.getLong(1),rs.getLong(2),rs.getLong(3),rs.getString(4),rs.getBigDecimal(5),rs.getString(6),
                rs.getObject(7,LocalDateTime.class),rs.getInt(8)),now,now,limit);
        for(Due row:due){
            String token=UUID.randomUUID().toString();
            if(jdbc.update("update seckill_payment_v2 set lease_token=?,lease_until=?,reconcile_attempts=reconcile_attempts+1,updated_at=? "+
                "where id=? and status in ('CREATING','WAITING') and (lease_until is null or lease_until<=?)",
                token,now.plusSeconds(30),now,row.id(),now)!=1)continue;
            try {
                // 1、恢复使用同一 SKPAY 商户号；渠道查询/创建均在领取租约之后、无业务锁时执行。
                var fact=provider.query(row.no());
                if(fact==null && clock.utcNow().isBefore(row.expireAt()))
                    fact=provider.createOrGet(new MockPaymentService.CreateCommand(row.no(),row.orderId(),row.userId(),
                        row.amount(),row.currency(),SeckillV2Clock.toInstant(row.expireAt())));
                if(fact!=null && "SUCCESS".equals(fact.status()))payments.confirmTrusted(fact);
                String target=fact==null?"CREATING":"CLOSED".equals(fact.status())?"CLOSED":"WAITING";
                jdbc.update("update seckill_payment_v2 set status=?,reconcile_next_at=?,lease_token=null,lease_until=null,updated_at=? "+
                    "where id=? and lease_token=? and status in ('CREATING','WAITING')",
                    target,clock.utcNow().plusSeconds(30),clock.utcNow(),row.id(),token);
            } catch(RuntimeException e){
                int delay=Math.min(300,1<<Math.min(8,row.attempts()+1));
                jdbc.update("update seckill_payment_v2 set reconcile_next_at=?,lease_token=null,lease_until=null,updated_at=? "+
                    "where id=? and lease_token=? and status in ('CREATING','WAITING')",
                    clock.utcNow().plusSeconds(delay),clock.utcNow(),row.id(),token);
            }
        }
    }
}
