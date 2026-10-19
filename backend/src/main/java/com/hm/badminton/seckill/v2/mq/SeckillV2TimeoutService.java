package com.hm.badminton.seckill.v2.mq;

import com.hm.badminton.seckill.v2.payment.SeckillV2CloseService;
import com.hm.badminton.seckill.v2.payment.SeckillV2RecoveryLedger;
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
    @org.springframework.beans.factory.annotation.Autowired
    private com.hm.badminton.config.SeckillV2Properties properties=new com.hm.badminton.config.SeckillV2Properties();
    private final JdbcTemplate jdbc;private final SeckillV2Clock clock;private final SeckillV2TimeoutPublisher publisher;
    private final SeckillV2CloseService close;
    private final SeckillV2RecoveryLedger recovery;
    public SeckillV2TimeoutService(JdbcTemplate jdbc,SeckillV2Clock clock,SeckillV2TimeoutPublisher publisher,SeckillV2CloseService close,SeckillV2RecoveryLedger recovery){
        this.jdbc=jdbc;this.clock=clock;this.publisher=publisher;this.close=close;this.recovery=recovery;
    }
    @Scheduled(fixedDelayString="${hm.seckill-v2.dispatch-scan-millis:1000}")
    public void dispatchScheduled(){dispatchDue(properties.getBatchSize());}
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
            boolean expired=!clock.utcNow().isBefore(item.closeCheckAt());
            try {
                if(expired){
                    // 2、到期直接进入同一关单入口；未知结果已持久化延期，不向 Broker 重发已过期消息。
                    close.closeExpiredOrder(item.id(),clock.now());continue;
                }
                var message=new TimeoutOrderMessage(Long.toString(item.id()),SeckillV2Clock.toInstant(item.payExpireAt()).toEpochMilli(),
                    SeckillV2Clock.toInstant(item.closeCheckAt()).toEpochMilli());
                var result=publisher.send(message);
                if(result==SeckillV2TimeoutPublisher.State.ACK) {
                    // 4、只有当前租约成功提交发布事实才消除对应诊断，过期发布器不能覆盖新一轮恢复。
                    if(jdbc.update("update seckill_order_v2 set timeout_publish_state='PUBLISHED',updated_at=? where id=? and timeout_lease_token=? and status in ('WAIT_PAY','CLOSING')",clock.utcNow(),item.id(),token)==1)
                        recovery.resolved("timeout-publish:"+item.id());
                }
                else
                    jdbc.update("update seckill_order_v2 set timeout_publish_state='PENDING',timeout_next_publish_at=?,updated_at=? where id=? and timeout_lease_token=? and status in ('WAIT_PAY','CLOSING')",
                        clock.utcNow().plusSeconds(5),clock.utcNow(),item.id(),token);
            } catch(RuntimeException e){
                // 3、单笔失败只延期该订单，既保存诊断又允许后面的订单继续扫描。
                if(expired)deferClose(item.id());
                else recovery.defer("timeout-publish:"+item.id(),"TIMEOUT",Long.toString(item.id()),"PUBLISH_PENDING","TIMEOUT_PUBLISH_FAILED",next->{
                    if(jdbc.update("update seckill_order_v2 set timeout_publish_state='PENDING',timeout_next_publish_at=?,updated_at=? where id=? and timeout_lease_token=? and status in ('WAIT_PAY','CLOSING')",
                        next,clock.utcNow(),item.id(),token)!=1)throw new IllegalStateException("timeout publish recovery state changed");
                });
            } finally {jdbc.update("update seckill_order_v2 set timeout_lease_token=null,timeout_lease_until=null where id=? and timeout_lease_token=?",item.id(),token);}
        }
    }
    @Scheduled(fixedDelayString="${hm.seckill-v2.recovery-scan-millis:5000}")
    public void reconcileScheduled(){reconcileExpired(properties.getBatchSize());}
    public void reconcileExpired(int limit){
        LocalDateTime now=clock.utcNow();
        List<Long> ids=jdbc.query("select id from seckill_order_v2 where (status='CLOSING' or (status='WAIT_PAY' and close_check_at<=?)) "+
            "and (close_next_retry_at is null or close_next_retry_at<=?) and (close_lease_until is null or close_lease_until<=?) order by close_check_at,id limit ?",
            (rs,n)->rs.getLong(1),now,now,now,limit);
        for(Long id:ids){
            String token=UUID.randomUUID().toString();
            if(jdbc.update("update seckill_order_v2 set close_lease_token=?,close_lease_until=? where id=? and status in ('WAIT_PAY','CLOSING') and (close_lease_until is null or close_lease_until<=?)",token,now.plusSeconds(30),id,now)!=1)continue;
            try{close.closeExpiredOrder(id,clock.now());}
            catch(RuntimeException e){deferClose(id);}
            finally{jdbc.update("update seckill_order_v2 set close_lease_token=null,close_lease_until=null where id=? and close_lease_token=?",id,token);}
        }
    }
    private void deferClose(long orderId){
        recovery.defer("timeout-close:"+orderId,"TIMEOUT",Long.toString(orderId),"CLOSING","TIMEOUT_CLOSE_FAILED",next->{
            if(jdbc.update("update seckill_order_v2 set close_next_retry_at=?,timeout_next_publish_at=?,timeout_publish_state=case when timeout_publish_state='INFLIGHT' then 'PENDING' else timeout_publish_state end,updated_at=? "+
                "where id=? and status in ('WAIT_PAY','CLOSING')",next,next,clock.utcNow(),orderId)!=1)
                throw new IllegalStateException("timeout close recovery state changed");
        });
    }
}
