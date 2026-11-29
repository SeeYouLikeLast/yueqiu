package com.hm.badminton.seckill.v2;
import com.hm.badminton.service.trade.impl.LegacySeckillGuard;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.assertj.core.api.Assertions.*;
class SeckillV2LegacyIsolationTest {
    @Test void unmigratedDisabledDeploymentNeverQueriesNewColumns() {
        var jdbc=new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:"+java.util.UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa",""));
        jdbc.execute("create table seckill_equipment(id bigint primary key,stock int)"); jdbc.update("insert into seckill_equipment values(1,5)");
        var guard=new LegacySeckillGuard(jdbc);
        assertThat(guard.isV1(2,1L)).isTrue(); guard.requireV1(2,1L);
        jdbc.execute("alter table seckill_equipment add column flow_version int default 1");
        jdbc.update("update seckill_equipment set flow_version=2");
        assertThat(guard.isV1(2,1L)).isFalse();
    }
    @Test void discoveryUsesBoundedMetadataAndStillExecutesRealLegacyGuard() throws Exception {
        var source=new DriverManagerDataSource("jdbc:h2:mem:"+java.util.UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(source);jdbc.execute("create table seckill_equipment(id bigint,flow_version int)");
        jdbc.update("insert into seckill_equipment values(1,2)");
        var bounded=new org.springframework.jdbc.datasource.DelegatingDataSource(source) {
            @Override public java.sql.Connection getConnection() throws java.sql.SQLException {
                var real=super.getConnection();
                return (java.sql.Connection)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{java.sql.Connection.class},(p,m,a)->{
                    if(m.getName().equals("getMetaData")) {
                        var metadata=real.getMetaData();
                        return java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{java.sql.DatabaseMetaData.class},(mp,mm,ma)->{
                            if(mm.getName().equals("getColumns") && (ma[2]==null || ma[3]==null))throw new AssertionError("unbounded schema scan");
                            try{return mm.invoke(metadata,ma);}catch(java.lang.reflect.InvocationTargetException e){throw e.getCause();}
                        });
                    }
                    try{return m.invoke(real,a);}catch(java.lang.reflect.InvocationTargetException e){throw e.getCause();}
                });
            }
        };
        assertThat(new LegacySeckillGuard(new JdbcTemplate(bounded)).isV1(2,1)).isFalse();
    }
    @Test void migratedDeploymentStillExcludesV2EvenWhenFeatureIsDisabled() throws Exception {
        var jdbc=SeckillV2SchemaTest.database();
        jdbc.update("insert into seckill_equipment(id,equipment_id,stock,flow_version) values(1,5,99,2)");
        var guard=new LegacySeckillGuard(jdbc);
        assertThat(guard.isV1(2,1L)).isFalse();
        assertThatThrownBy(()->guard.requireV1(2,1L)).isInstanceOf(com.hm.badminton.common.BusinessException.class);
        assertThat(guard.isV1(2,999L)).isTrue();
        assertThat(jdbc.queryForObject("select stock from seckill_equipment where id=1",Integer.class)).isEqualTo(99);
    }
    @AfterAll static void cleanup(){SeckillV2SchemaTest.cleanupMysql();}
}
