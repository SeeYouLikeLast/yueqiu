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
