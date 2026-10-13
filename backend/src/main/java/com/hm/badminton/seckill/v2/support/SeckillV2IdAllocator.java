package com.hm.badminton.seckill.v2.support;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2IdAllocator {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private long next, end;
    public SeckillV2IdAllocator(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc=jdbc; transaction=new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    public synchronized long nextId() {
        if(next==end) {
            // 1、独立事务锁定全局分段计数器；调用方回滚和进程重启不能重用已分配区间。
            Long start=transaction.execute(s->{
                long value=jdbc.queryForObject("select next_id from seckill_id_segment_v2 where segment_key='global' for update",Long.class);
                if(value<=0 || value>Long.MAX_VALUE-1000) throw new IllegalStateException("v2 id space exhausted");
                if(jdbc.update("update seckill_id_segment_v2 set next_id=? where segment_key='global'",value+1000)!=1)
                    throw new IllegalStateException("v2 id segment missing");
                return value;
            });
            next=start; end=start+1000;
        }
        // 2、仅区间耗尽时访问数据库；同步保护同一实例内的并发领取。
        return next++;
    }
}
