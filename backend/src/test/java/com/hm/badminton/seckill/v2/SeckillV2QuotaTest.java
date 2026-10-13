package com.hm.badminton.seckill.v2;

import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.hm.badminton.seckill.v2.mapper.*;
import com.hm.badminton.seckill.v2.service.SeckillV2InventoryService;
import com.hm.badminton.seckill.v2.support.SeckillV2Clock;
import com.hm.badminton.utils.IdGenerator;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import javax.sql.DataSource;
import java.time.*;
import static org.assertj.core.api.Assertions.*;

class SeckillV2QuotaTest {
    static volatile java.util.concurrent.CyclicBarrier initialLogReads;
    static final java.util.concurrent.atomic.AtomicInteger gateReads=new java.util.concurrent.atomic.AtomicInteger();
    AnnotationConfigApplicationContext context;
    JdbcTemplate jdbc;
    SeckillV2InventoryService service;
    @BeforeEach void setup() {
        context = new AnnotationConfigApplicationContext(Config.class);
        jdbc = context.getBean(JdbcTemplate.class);
        service = context.getBean(SeckillV2InventoryService.class);
        jdbc.execute("create table equipment(id bigint primary key, stock int not null, status int)");
        jdbc.execute("create table venue(id bigint primary key, venue_id bigint, status int)");
        jdbc.execute("create table venue_inventory(id bigint primary key, product_id bigint, venue_id bigint, service_date date, start_time time, total_stock int, available_stock int, locked_stock int, sold_stock int, status varchar(16), updated_at datetime)");
        jdbc.execute("create table order_seckill_equipment(id bigint primary key, seckill_id bigint)");
        jdbc.execute("create table order_seckill_venue(id bigint primary key, seckill_id bigint)");
        jdbc.update("insert into equipment values(5,10,1)");
        jdbc.update("insert into seckill_equipment(id,equipment_id,stock,status,start_at,end_at,flow_version) values(1,5,100,1,'2026-10-14 00:00:00','2026-10-15 00:00:00',2)");
        pool(2,1,5,null);
    }
    @AfterEach void close() { initialLogReads=null; context.close(); }
    @AfterAll static void cleanup() { SeckillV2SchemaTest.cleanupMysql(); }
    void pool(int type,long activity,long product,Long inventory) {
        jdbc.update("insert into seckill_stock_v2(type,activity_id,product_id,inventory_id,status,created_at,updated_at) values(?,?,?,?,'PREPARING',current_timestamp,current_timestamp)",type,activity,product,inventory);
    }
    int number(String sql) { return jdbc.queryForObject(sql,Integer.class); }

    @Test void equipmentAllocationConservesStockAndReplaysWithoutDeductingTwice() {
        service.allocateQuota(2,1L,null,3,"eq-allocate");
        service.allocateQuota(2,1L,null,3,"eq-allocate");
        assertThat(number("select stock from equipment where id=5")).isEqualTo(7);
        assertThat(number("select total_stock from seckill_stock_v2 where activity_id=1")).isEqualTo(3);
        assertThat(number("select available_stock from seckill_stock_v2 where activity_id=1")).isEqualTo(3);
        assertThat(number("select stock from seckill_equipment where id=1")).isEqualTo(100);
        assertThat(number("select count(*) from seckill_quota_log_v2")).isEqualTo(1);
    }
    @Test void conflictingOperationCannotMoveAdditionalInventory() {
        service.allocateQuota(2,1L,null,3,"same");
        assertThatThrownBy(() -> service.allocateQuota(2,1L,null,4,"same")).isInstanceOf(IllegalStateException.class);
        assertThat(number("select stock from equipment where id=5")).isEqualTo(7);
    }
    @Test void insufficientSourceRollsBackQuotaLogAndPool() {
        assertThatThrownBy(() -> service.allocateQuota(2,1L,null,11,"too-many")).isInstanceOf(IllegalStateException.class);
        assertThat(number("select stock from equipment where id=5")).isEqualTo(10);
        assertThat(number("select total_stock from seckill_stock_v2 where activity_id=1")).isZero();
        assertThat(number("select count(*) from seckill_quota_log_v2")).isZero();
    }
    @Test void laterPoolFailureRollsBackEarlierSourceMutation() {
        jdbc.execute("alter table seckill_stock_v2 add constraint fixture_fail check(total_stock=0)");
        assertThatThrownBy(() -> service.allocateQuota(2,1L,null,3,"rollback"))
                .isInstanceOf(org.springframework.dao.DataAccessException.class).hasMessageContaining("constraint");
        assertThat(number("select stock from equipment where id=5")).isEqualTo(10);
        assertThat(number("select count(*) from seckill_quota_log_v2")).isZero();
    }
    @Test void allocationRejectsOpenLegacyAndHistoricalActivities() {
        jdbc.update("update seckill_stock_v2 set status='OPEN'");
        assertThatThrownBy(() -> service.allocateQuota(2,1L,null,1,"open")).isInstanceOf(IllegalStateException.class);
        jdbc.update("update seckill_stock_v2 set status='PREPARING'");
        jdbc.update("update seckill_equipment set flow_version=1 where id=1");
        assertThatThrownBy(() -> service.allocateQuota(2,1L,null,1,"v1")).isInstanceOf(IllegalStateException.class);
        jdbc.update("update seckill_equipment set flow_version=2 where id=1");
        jdbc.update("insert into order_seckill_equipment values(1,1)");
        assertThatThrownBy(() -> service.allocateQuota(2,1L,null,1,"history")).isInstanceOf(IllegalStateException.class);
        assertThat(number("select stock from equipment where id=5")).isEqualTo(10);
    }
    @Test void realVenueAllocationMovesAvailableAndTotalTogether() {
        venue(20L,"2026-10-14");
        service.allocateQuota(1,2L,100L,3,"venue");
        assertThat(number("select total_stock from venue_inventory where id=100")).isEqualTo(7);
        assertThat(number("select available_stock from venue_inventory where id=100")).isEqualTo(4);
        assertThat(number("select locked_stock from venue_inventory where id=100")).isEqualTo(2);
        assertThat(number("select sold_stock from venue_inventory where id=100")).isEqualTo(1);
        assertThat(number("select total_stock from seckill_stock_v2 where activity_id=2")).isEqualTo(3);
    }
    @Test void demoPastAndMismatchedVenueInventoryCannotBeAllocated() {
        venue(null,"2026-10-14");
        assertThatThrownBy(() -> service.allocateQuota(1,2L,100L,1,"demo")).isInstanceOf(IllegalStateException.class);
        jdbc.update("update venue set venue_id=20");
        jdbc.update("update venue_inventory set venue_id=20,service_date='2026-10-12'");
        assertThatThrownBy(() -> service.allocateQuota(1,2L,100L,1,"past")).isInstanceOf(IllegalStateException.class);
        jdbc.update("update venue_inventory set service_date='2026-10-14',product_id=99");
        assertThatThrownBy(() -> service.allocateQuota(1,2L,100L,1,"mismatch")).isInstanceOf(IllegalStateException.class);
        assertThat(number("select total_stock from venue_inventory where id=100")).isEqualTo(10);
    }
    @Test void invalidCommandsCannotCreateQuotaLogs() {
        assertThatThrownBy(() -> service.allocateQuota(3,1L,null,1,"bad-type")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.allocateQuota(2,1L,null,0,"zero")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.allocateQuota(2,1L,100L,1,"equipment-binding")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.allocateQuota(1,2L,null,1,"venue-binding")).isInstanceOf(IllegalArgumentException.class);
        assertThat(number("select count(*) from seckill_quota_log_v2")).isZero();
    }
    @Test void concurrentSameOperationReplaysAfterBothTransactionsObservedNoLog() throws Exception {
        initialLogReads=new java.util.concurrent.CyclicBarrier(2); gateReads.set(0);
        try (var executor=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var a=executor.submit(() -> service.allocateQuota(2,1L,null,3,"concurrent-replay"));
            var b=executor.submit(() -> service.allocateQuota(2,1L,null,3,"concurrent-replay"));
            a.get(10,java.util.concurrent.TimeUnit.SECONDS); b.get(10,java.util.concurrent.TimeUnit.SECONDS);
        }
        assertThat(number("select stock from equipment where id=5")).isEqualTo(7);
        assertThat(number("select total_stock from seckill_stock_v2 where activity_id=1")).isEqualTo(3);
        assertThat(number("select count(*) from seckill_quota_log_v2")).isEqualTo(1);
    }
    void venue(Long venue,String day) {
        jdbc.update("insert into venue values(10,?,1)",venue);
        jdbc.update("insert into venue_inventory values(100,10,?,?, '09:00:00',10,7,2,1,'可售',current_timestamp)",venue,day);
        jdbc.update("insert into seckill_venue(id,venue_id,stock,status,start_at,end_at,flow_version,inventory_id) values(2,10,100,1,'2026-10-14 00:00:00','2026-10-15 00:00:00',2,100)");
        pool(1,2,10,100L);
    }
    @Configuration @EnableTransactionManagement static class Config {
        @Bean JdbcTemplate jdbc() throws Exception { return SeckillV2SchemaTest.database(); }
        @Bean DataSource dataSource(JdbcTemplate jdbc) { return jdbc.getDataSource(); }
        @Bean DataSourceTransactionManager transactions(DataSource ds) { return new DataSourceTransactionManager(ds); }
        @Bean SqlSessionFactory factory(DataSource ds) throws Exception {
            var bean = new MybatisSqlSessionFactoryBean(); bean.setDataSource(ds);
            var configuration = new com.baomidou.mybatisplus.core.MybatisConfiguration();
            configuration.setMapUnderscoreToCamelCase(true);
            configuration.addMappers("com.hm.badminton.seckill.v2.mapper");
            bean.setConfiguration(configuration); return bean.getObject();
        }
        @Bean SqlSessionTemplate session(SqlSessionFactory factory) { return new SqlSessionTemplate(factory); }
        @Bean SeckillStockMapper stock(SqlSessionTemplate session) { return session.getMapper(SeckillStockMapper.class); }
        @Bean SeckillQuotaLogMapper logs(SqlSessionTemplate session) {
            var delegate=session.getMapper(SeckillQuotaLogMapper.class);
            // Test-only scheduling at the real database read boundary; every mapper operation still executes real SQL.
            return (SeckillQuotaLogMapper)java.lang.reflect.Proxy.newProxyInstance(
                    SeckillQuotaLogMapper.class.getClassLoader(),new Class<?>[]{SeckillQuotaLogMapper.class},(proxy,method,args) -> {
                        Object result;
                        try { result=method.invoke(delegate,args); }
                        catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
                        var gate=initialLogReads;
                        if (gate!=null && method.getName().equals("selectByOperationId") && gateReads.incrementAndGet()<=2) {
                            gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
                        }
                        return result;
                    });
        }
        @Bean SeckillQuotaSourceMapper source(SqlSessionTemplate session) { return session.getMapper(SeckillQuotaSourceMapper.class); }
        @Bean SeckillV2InventoryService inventory(SeckillStockMapper stock, SeckillQuotaLogMapper logs, SeckillQuotaSourceMapper source, JdbcTemplate jdbc, DataSourceTransactionManager transactions) {
            return new SeckillV2InventoryService(stock,logs,source,new com.hm.badminton.seckill.v2.support.SeckillV2IdAllocator(jdbc,transactions),new SeckillV2Clock(Clock.fixed(Instant.parse("2026-10-13T03:00:00Z"),ZoneOffset.UTC)));
        }
    }
}
