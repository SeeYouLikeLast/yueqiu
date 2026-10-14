package com.hm.badminton.seckill.v2.mq;

import com.hm.badminton.seckill.v2.payment.SeckillV2CloseService;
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
public class SeckillV2TimeoutService {
    private record Due(long id,LocalDateTime payExpireAt,LocalDateTime closeCheckAt){}
    private final JdbcTemplate jdbc;private final SeckillV2Clock clock;private final SeckillV2TimeoutPublisher publisher;
    private final SeckillV2CloseService close;
    public SeckillV2TimeoutService(JdbcTemplate jdbc,SeckillV2Clock clock,SeckillV2TimeoutPublisher publisher,SeckillV2CloseService close){
        this.jdbc=jdbc;this.clock=clock;this.publisher=publisher;this.close=close;
    }
    @Scheduled(fixedDelayString="${hm.seckill-v2.dispatch-scan-millis:1000}")
    public void dispatchScheduled(){dispatchDue(100);}
    public void dispatchDue(int limit){
        LocalDateTime now=clock.utcNow();
        List<Due> due=jdbc.query("select id,pay_expire_at,close_check_at from seckill_order_v2 where timeout_publish_state in ('PENDING','INFLIGHT') "+
            "and status in ('WAIT_PAY','CLOSING') and (timeout_next_publish_at is null or timeout_next_publish_at<=?) "+
            "and (timeout_lease_until is null or timeout_lease_until<=?) order by id limit ?",
            (rs,n)->new Due(rs.getLong(1),rs.getObject(2,LocalDateTime.class),rs.getObject(3,LocalDateTime.class)),now,now,limit);
        for(Due item:due){
            String token=UUID.randomUUID().toString();
            if(jdbc.update("update seckill_order_v2 set timeout_publish_state='INFLIGHT',timeout_lease_token=?,timeout_lease_until=?,timeout_publish_attempts=timeout_publish_attempts+1,updated_at=? "+
                "where id=? and status in ('WAIT_PAY','CLOSING') and timeout_publish_state in ('PENDING','INFLIGHT') and (timeout_lease_until is null or timeout_lease_until<=?)",
                token,now.plusSeconds(30),now,item.id(),now)!=1)continue;
            if(!clock.utcNow().isBefore(item.closeCheckAt())){
                // 2、到期直接进入同一关单入口；不向 Broker 发送已过期的“新”定时消息。
                close.closeExpiredOrder(item.id(),clock.now());continue;
            }
            var message=new TimeoutOrderMessage(Long.toString(item.id()),SeckillV2Clock.toInstant(item.payExpireAt()).toEpochMilli(),
                SeckillV2Clock.toInstant(item.closeCheckAt()).toEpochMilli());
            var result=publisher.send(message);
            if(result==SeckillV2TimeoutPublisher.State.ACK)
                jdbc.update("update seckill_order_v2 set timeout_publish_state='PUBLISHED',timeout_lease_token=null,timeout_lease_until=null,updated_at=? where id=? and timeout_lease_token=? and status in ('WAIT_PAY','CLOSING')",clock.utcNow(),item.id(),token);
            else
                jdbc.update("update seckill_order_v2 set timeout_publish_state='PENDING',timeout_next_publish_at=?,timeout_lease_token=null,timeout_lease_until=null,updated_at=? where id=? and timeout_lease_token=? and status in ('WAIT_PAY','CLOSING')",
                    clock.utcNow().plusSeconds(5),clock.utcNow(),item.id(),token);
        }
    }
    @Scheduled(fixedDelayString="${hm.seckill-v2.recovery-scan-millis:5000}")
    public void reconcileScheduled(){reconcileExpired(100);}
    public void reconcileExpired(int limit){
        LocalDateTime now=clock.utcNow();
        List<Long> ids=jdbc.query("select id from seckill_order_v2 where (status='CLOSING' or (status='WAIT_PAY' and close_check_at<=?)) "+
            "and (close_next_retry_at is null or close_next_retry_at<=?) and (close_lease_until is null or close_lease_until<=?) order by close_check_at,id limit ?",
            (rs,n)->rs.getLong(1),now,now,now,limit);
        for(Long id:ids){
            String token=UUID.randomUUID().toString();
            if(jdbc.update("update seckill_order_v2 set close_lease_token=?,close_lease_until=? where id=? and status in ('WAIT_PAY','CLOSING') and (close_lease_until is null or close_lease_until<=?)",token,now.plusSeconds(30),id,now)!=1)continue;
            try{close.closeExpiredOrder(id,clock.now());}
            finally{jdbc.update("update seckill_order_v2 set close_lease_token=null,close_lease_until=null where id=? and close_lease_token=?",id,token);}
        }
    }
}
