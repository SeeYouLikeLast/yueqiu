package com.hm.badminton.seckill.v2;

import java.net.Socket;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Exact disposable schema/loopback resources only; no Broker or application startup. */
@EnabledIfSystemProperty(named="seckillV2.live",matches="true")
class SeckillV2LiveFixtureCleanupTest {
    JdbcTemplate admin(){return new JdbcTemplate(new DriverManagerDataSource(
        "jdbc:mysql://127.0.0.1:23307/hm_seckill_v2_test?useSSL=false&allowPublicKeyRetrieval=true","root",System.getenv("SECKILL_V2_TEST_MYSQL_PASSWORD")));}
    boolean exists(String schema){return admin().queryForObject("select count(*) from information_schema.schemata where schema_name=?",Integer.class,schema)>0;}
    void dropIfPresent(String schema){if(schema!=null){SeckillV2LiveFixture.guardSchema(schema);admin().execute("drop database if exists "+schema);}}
    @Test void initializationFailureAfterCreateDropsExactlyTheAcquiredSchema() {
        var schema=new AtomicReference<String>();
        try {
            assertThatThrownBy(()->new SeckillV2LiveFixture(jdbc->{
                schema.set(jdbc.queryForObject("select database()",String.class));
                throw new IllegalStateException("controlled initialization failure");
            })).hasMessage("controlled initialization failure");
            assertThat(schema.get()).isNotNull();
            assertThat(exists(schema.get())).isFalse();
        } finally {dropIfPresent(schema.get());}
    }
    @Test void redisCleanupFailureStillClosesSmtpApplicationAndSchema() throws Exception {
        var fixture=new SeckillV2LiveFixture();int port=fixture.smtp.port();
        var app=mock(ServletWebServerApplicationContext.class);var redis=mock(StringRedisTemplate.class);
        when(app.getBean(StringRedisTemplate.class)).thenReturn(redis);
        when(redis.keys(anyString())).thenThrow(new IllegalStateException("controlled redis cleanup failure"));
        doThrow(new IllegalStateException("controlled application cleanup failure")).when(app).close();
        fixture.app=app;fixture.activities.add(98001L);
        try {
            assertThatThrownBy(fixture::close).hasMessage("controlled redis cleanup failure")
                .satisfies(error->assertThat(error.getSuppressed()).extracting(Throwable::getMessage).containsExactly("controlled application cleanup failure"));
            assertThat(exists(fixture.schema)).isFalse();
            assertThatThrownBy(()->{try(var socket=new Socket("127.0.0.1",port)) {}}).isInstanceOf(java.io.IOException.class);
            verify(app).close();
        } finally {fixture.app=null;fixture.smtp.close();dropIfPresent(fixture.schema);}
    }
}
