package com.hm.badminton.seckill.v2.payment;

import com.hm.badminton.seckill.v2.support.SeckillV2Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2RefundService {
    private record Due(long id,String refundNo,String paymentNo,int attempts){}
    private final JdbcTemplate jdbc;private final SeckillV2Clock clock;private final MockPaymentService provider;
    @org.springframework.beans.factory.annotation.Autowired
    private com.hm.badminton.config.SeckillV2Properties properties=new com.hm.badminton.config.SeckillV2Properties();
    public SeckillV2RefundService(JdbcTemplate jdbc,SeckillV2Clock clock,MockPaymentService provider){this.jdbc=jdbc;this.clock=clock;this.provider=provider;}
    @Scheduled(fixedDelayString="${hm.seckill-v2.recovery-scan-millis:5000}")
    public void scheduled(){refundDue(properties.getBatchSize());}
    public void refundDue(int limit){
        LocalDateTime now=clock.utcNow();
        List<Due> rows=jdbc.query("select id,refund_no,merchant_payment_no,attempts from seckill_refund_v2 where status in ('PENDING','PROCESSING') "+
            "and (next_retry_at is null or next_retry_at<=?) and (lease_until is null or lease_until<=?) order by id limit ?",
            (rs,n)->new Due(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getInt(4)),now,now,limit);
        for(Due row:rows){
            String token=UUID.randomUUID().toString();
            if(jdbc.update("update seckill_refund_v2 set status='PROCESSING',lease_token=?,lease_until=?,attempts=attempts+1,updated_at=? "+
                "where id=? and status in ('PENDING','PROCESSING') and (lease_until is null or lease_until<=?)",
                token,now.plusSeconds(30),now,row.id(),now)!=1)continue;
            try {
                // 1、退款调用在领取租约事务外；超时重试同一个退款号以查回已提交渠道事实。
                var result=provider.refund(row.refundNo(),row.paymentNo());
                if(!"SUCCESS".equals(result.status()))throw new IllegalStateException("refund not final");
                jdbc.update("update seckill_refund_v2 set status='SUCCESS',refunded_at=?,lease_token=null,lease_until=null,last_error_code=null,updated_at=? where id=? and lease_token=?",
                    clock.utcNow(),clock.utcNow(),row.id(),token);
            } catch(RuntimeException e){
                int delay=Math.min(300,1<<Math.min(8,row.attempts()+1));
                jdbc.update("update seckill_refund_v2 set status='PROCESSING',next_retry_at=?,lease_token=null,lease_until=null,last_error_code='PROVIDER_UNKNOWN',updated_at=? where id=? and lease_token=?",
                    clock.utcNow().plusSeconds(delay),clock.utcNow(),row.id(),token);
            }
        }
    }
}
