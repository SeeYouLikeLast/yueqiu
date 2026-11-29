package com.hm.badminton.seckill.v2.payment;

import com.hm.badminton.config.SeckillV2Properties;
import com.hm.badminton.seckill.v2.support.SeckillV2Clock;
import com.hm.badminton.seckill.v2.support.SeckillV2IdAllocator;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Durable, sanitized recovery diagnostics shared by v2 payment and timeout workers. */
@Component
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2RecoveryLedger {
    private static final Logger log=LoggerFactory.getLogger(SeckillV2RecoveryLedger.class);
    private record State(int attempts,LocalDateTime createdAt) {}
    private record Deferral(LocalDateTime next,boolean prolonged,int attempts) {}
    private final JdbcTemplate jdbc;private final TransactionTemplate transaction;private final SeckillV2Clock clock;
    private final SeckillV2IdAllocator ids;private final SeckillV2Properties properties;
    public SeckillV2RecoveryLedger(JdbcTemplate jdbc,PlatformTransactionManager manager,SeckillV2Clock clock,
        SeckillV2IdAllocator ids,SeckillV2Properties properties){
        this.jdbc=jdbc;this.transaction=new TransactionTemplate(manager);this.clock=clock;this.ids=ids;this.properties=properties;
    }
    public LocalDateTime defer(String taskKey,String kind,String bizId,String state,String errorCode,Consumer<LocalDateTime> schedule){
        if(!java.util.Set.of("TIMEOUT","PAYMENT").contains(kind) || !errorCode.matches("[A-Z_]{3,64}"))
            throw new IllegalArgumentException("invalid recovery diagnostic");
        long id=ids.nextId();
        Deferral result=transaction.execute(tx->{
            LocalDateTime now=clock.utcNow();
            // 1、先按唯一业务键建立可重试诊断，再锁行累计次数；调度字段与诊断在同一短事务提交。
            jdbc.update("insert into seckill_recovery_task(id,task_key,kind,biz_id,status,created_at,updated_at) "+
                "values(?,?,?,?,'PENDING',?,?) on duplicate key update task_key=task_key",id,taskKey,kind,bizId,now,now);
            List<State> rows=jdbc.query("select attempts,created_at from seckill_recovery_task where task_key=? for update",
                (rs,n)->new State(rs.getInt(1),rs.getObject(2,LocalDateTime.class)),taskKey);
            if(rows.size()!=1)throw new IllegalStateException("recovery task missing");
            State prior=rows.getFirst();int attempt=prior.attempts()+1;
            long base=Math.min(properties.getRetryMaxSeconds(),1L<<Math.min(9,attempt-1));
            LocalDateTime next=now.plusSeconds(base).plusNanos(ThreadLocalRandom.current().nextInt(1001)*1_000_000L);
            boolean prolonged=!now.isBefore(prior.createdAt().plusMinutes(5));
            String note=(prolonged?"ALERT_PROLONGED;":"")+"STATE="+state;
            jdbc.update("update seckill_recovery_task set status='PENDING',attempts=?,next_run_at=?,last_error_code=?,audit_note=?,updated_at=? where task_key=?",
                attempt,next,errorCode,note,now,taskKey);
            schedule.accept(next);
            return new Deferral(next,prolonged,attempt);
        });
        if(result.prolonged()) log.warn("V2 recovery prolonged: kind={}, bizId={}, errorCode={}, attempts={}",kind,bizId,errorCode,result.attempts());
        return result.next();
    }
    public void resolved(String taskKey){
        jdbc.update("update seckill_recovery_task set status='DONE',next_run_at=null,updated_at=? where task_key=? and status='PENDING'",
            clock.utcNow(),taskKey);
    }
}
