package com.hm.badminton.seckill.v2;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterAll;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.core.io.ByteArrayResource;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;

class SeckillV2SchemaTest {
    private static final java.util.Map<String,DriverManagerDataSource> MYSQL_FIXTURES=new java.util.LinkedHashMap<>();
    static JdbcTemplate database() throws Exception {
        boolean mysql=Boolean.getBoolean("seckillV2.mysql");
        DriverManagerDataSource source;
        if (mysql) {
            // Only the explicitly provisioned disposable test instance is permitted.
            String schema="hm_seckill_v2_task1_"+UUID.randomUUID().toString().replace("-","");
            String password=System.getenv("SECKILL_V2_TEST_MYSQL_PASSWORD");
            var admin=new DriverManagerDataSource("jdbc:mysql://127.0.0.1:23307/hm_seckill_v2_test?serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true", "root", password);
            new JdbcTemplate(admin).execute("create database "+schema+" character set utf8mb4");
            MYSQL_FIXTURES.put(schema,admin);
            source=new DriverManagerDataSource("jdbc:mysql://127.0.0.1:23307/"+schema+"?serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true", "root", password);
        } else source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;INIT=SET TIME ZONE 'UTC'", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("create table seckill_equipment(id bigint primary key, equipment_id bigint, stock int, status int, start_at datetime, end_at datetime)");
        jdbc.execute("create table seckill_venue(id bigint primary key, venue_id bigint, stock int, status int, start_at datetime, end_at datetime)");
        jdbc.execute("insert into seckill_equipment values(999, 5, 7, 1, current_timestamp, current_timestamp)");
        var migration = new ClassPathResource("db/migration/V20261013__seckill_v2.sql");
        assertThat(migration.exists()).as("explicit additive v2 migration must exist").isTrue();
        // H2 does not implement MySQL engine or per-column ASCII binary collation.
        String sql = migration.getContentAsString(StandardCharsets.UTF_8);
        if (!mysql) sql=sql.replaceAll("(?i)character set ascii collate ascii_bin", "")
                .replaceAll("(?i)engine=InnoDB default charset=utf8mb4", "");
        try (var connection = source.getConnection()) {
            ScriptUtils.executeSqlScript(connection, new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8)));
        }
        return jdbc;
    }
    @AfterAll static void cleanupMysql() {
        MYSQL_FIXTURES.forEach((schema,admin) -> {
            if (!schema.matches("hm_seckill_v2_task1_[0-9a-f]{32}")) throw new IllegalStateException("unexpected test schema");
            new JdbcTemplate(admin).execute("drop database "+schema);
        });
        MYSQL_FIXTURES.clear();
    }

    @Test void migrationPreservesLegacyActivityAndCreatesRecoveryTables() throws Exception {
        var jdbc = database();
        assertThat(jdbc.queryForObject("select stock from seckill_equipment where id=999", Integer.class)).isEqualTo(7);
        assertThat(jdbc.queryForObject("select flow_version from seckill_equipment where id=999", Integer.class)).isEqualTo(1);
        for (String table : new String[]{"seckill_request_v2", "seckill_stock_v2", "seckill_quota_log_v2", "seckill_qualification_v2", "seckill_order_v2", "seckill_reservation_v2", "seckill_payment_v2", "mock_payment_v2", "seckill_mail_task", "seckill_refund_v2", "mock_refund_v2", "seckill_recovery_task"}) {
            assertThat(jdbc.queryForObject("select count(*) from " + table, Integer.class)).isZero();
        }
    }

    @Test void stockRejectsNegativeNonconservedOrUnboundVenueQuota() throws Exception {
        var jdbc = database();
        String insert = "insert into seckill_stock_v2(type,activity_id,product_id,total_stock,available_stock,locked_stock,sold_stock,status,created_at,updated_at) values(?,1,5,?,?,?,?, 'PREPARING', current_timestamp,current_timestamp)";
        assertThatThrownBy(() -> jdbc.update(insert,2,5,-1,3,3)).isInstanceOf(org.springframework.dao.DataAccessException.class).hasMessageContaining("constraint");
        assertThatThrownBy(() -> jdbc.update(insert,2,5,2,2,2)).isInstanceOf(org.springframework.dao.DataAccessException.class).hasMessageContaining("constraint");
        assertThatThrownBy(() -> jdbc.update(insert,1,5,5,0,0)).isInstanceOf(org.springframework.dao.DataAccessException.class).hasMessageContaining("constraint");
        jdbc.update(insert,2,5,5,0,0);
        assertThatThrownBy(() -> jdbc.update("update seckill_stock_v2 set status='INVALID'"))
                .isInstanceOf(org.springframework.dao.DataAccessException.class).hasMessageContaining("constraint");
    }

    @Test void quotaOperationAndQualificationOwnerAreDatabaseConstraints() throws Exception {
        var jdbc = database();
        String log = "insert into seckill_quota_log_v2(id,operation_id,type,activity_id,product_id,action,quantity,created_at,updated_at) values(?,'operation',2,1,5,'ALLOCATE',?,current_timestamp,current_timestamp)";
        jdbc.update(log,1,3);
        assertThatThrownBy(() -> jdbc.update(log,2,3)).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        assertThatThrownBy(() -> jdbc.update(log,2,0)).isInstanceOf(org.springframework.dao.DataAccessException.class).hasMessageContaining("constraint");
        assertThatThrownBy(() -> jdbc.update("insert into seckill_qualification_v2(type,activity_id,user_id,status,created_at,updated_at) values(2,1,1,'HELD',current_timestamp,current_timestamp)"))
                .isInstanceOf(org.springframework.dao.DataAccessException.class).hasMessageContaining("constraint");
    }
}
