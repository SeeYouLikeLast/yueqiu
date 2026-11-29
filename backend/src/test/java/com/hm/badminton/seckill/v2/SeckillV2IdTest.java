package com.hm.badminton.seckill.v2;

import com.hm.badminton.seckill.v2.support.SeckillV2IdAllocator;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

class SeckillV2IdTest {
    @AfterAll static void cleanup() { SeckillV2SchemaTest.cleanupMysql(); }
    @Test void twoInstancesAndRestartNeverReuseRanges() throws Exception {
        var jdbc=SeckillV2SchemaTest.database(); var tx=new DataSourceTransactionManager(jdbc.getDataSource());
        var a=new SeckillV2IdAllocator(jdbc,tx); var b=new SeckillV2IdAllocator(jdbc,tx);
        var all=java.util.concurrent.ConcurrentHashMap.<Long>newKeySet();
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var x=pool.submit(()->{for(int i=0;i<1200;i++) assertThat(all.add(a.nextId())).isTrue();});
            var y=pool.submit(()->{for(int i=0;i<1200;i++) assertThat(all.add(b.nextId())).isTrue();});
            x.get(); y.get();
        }
        assertThat(all).hasSize(2400);
        long next=new SeckillV2IdAllocator(jdbc,tx).nextId();
        assertThat(next).isGreaterThan(all.stream().mapToLong(Long::longValue).max().orElseThrow());
    }
    @Test void committedRangeSurvivesCallerRollbackAndOverflowFailsClosed() throws Exception {
        var jdbc=SeckillV2SchemaTest.database(); var tx=new DataSourceTransactionManager(jdbc.getDataSource());
        long[] id={0};
        new TransactionTemplate(tx).execute(s->{ id[0]=new SeckillV2IdAllocator(jdbc,tx).nextId(); s.setRollbackOnly(); return null; });
        assertThat(new SeckillV2IdAllocator(jdbc,tx).nextId()).isEqualTo(id[0]+1000);
        jdbc.update("update seckill_id_segment_v2 set next_id=?",Long.MAX_VALUE-999);
        assertThatThrownBy(()->new SeckillV2IdAllocator(jdbc,tx).nextId()).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("select next_id from seckill_id_segment_v2",Long.class)).isEqualTo(Long.MAX_VALUE-999);
    }
}
