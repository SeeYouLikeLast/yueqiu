package com.hm.badminton.seckill.v2;

import com.hm.badminton.seckill.v2.payment.MockPaymentService;
import com.hm.badminton.seckill.v2.support.SeckillV2Clock;
import java.math.BigDecimal;
import java.time.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import static org.assertj.core.api.Assertions.*;

class SeckillV2MockPaymentTest {
    JdbcTemplate jdbc;
    MockPaymentService provider;
    final Instant deadline=Instant.now().plusSeconds(60);
    @BeforeEach void setup() throws Exception {
        jdbc=SeckillV2SchemaTest.database();
        provider=new MockPaymentService(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),
            new SeckillV2Clock(Clock.fixed(Instant.now().minusSeconds(60),ZoneOffset.UTC)));
    }
    @AfterAll static void cleanup() {SeckillV2SchemaTest.cleanupMysql();}
    @Test void exactDeadlineRejectsPaymentAndKeepsClosedTombstone() {
        var command=new MockPaymentService.CreateCommand("SKPAY10",10,1,new BigDecimal("99.00"),"CNY",deadline);
        assertThat(provider.createOrGet(command).status()).isEqualTo("CREATED");
        jdbc.update("update mock_payment_v2 set expire_at=current_timestamp(3) where merchant_payment_no='SKPAY10'");
        assertThatThrownBy(() -> provider.confirm(1,"SKPAY10","00000000-0000-0000-0000-000000000001"))
            .isInstanceOf(IllegalStateException.class);
        assertThat(provider.closeOrSeal("SKPAY10").status()).isEqualTo("CLOSED");
        assertThat(provider.createOrGet(command).status()).isEqualTo("CLOSED");
    }
    @Test void closingAbsentProviderSealsMerchantNumberAgainstLaterCreation() {
        assertThat(provider.closeOrSeal("SKPAY11").status()).isEqualTo("CLOSED");
        var command=new MockPaymentService.CreateCommand("SKPAY11",11,1,new BigDecimal("99.00"),"CNY",deadline.plusSeconds(60));
        assertThat(provider.createOrGet(command).status()).isEqualTo("CLOSED");
        assertThatThrownBy(() -> provider.confirm(1,"SKPAY11","00000000-0000-0000-0000-000000000002"))
            .isInstanceOf(IllegalArgumentException.class);
    }
    @Test void successfulFactSurvivesCloseAndDuplicateRefund() {
        var early=new MockPaymentService(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),
            new SeckillV2Clock(Clock.systemUTC()));
        early.createOrGet(new MockPaymentService.CreateCommand("SKPAY12",12,1,new BigDecimal("99.00"),"CNY",deadline));
        var paid=early.confirm(1,"SKPAY12","00000000-0000-0000-0000-000000000003");
        assertThat(early.confirm(1,"SKPAY12","00000000-0000-0000-0000-000000000003").providerTradeNo()).isEqualTo(paid.providerTradeNo());
        assertThat(provider.closeOrSeal("SKPAY12").status()).isEqualTo("SUCCESS");
        assertThat(provider.refund("SKREF12","SKPAY12").status()).isEqualTo("SUCCESS");
        assertThat(provider.refund("SKREF12","SKPAY12").status()).isEqualTo("SUCCESS");
        assertThat(jdbc.queryForObject("select count(*) from mock_refund_v2",Integer.class)).isEqualTo(1);
    }
}
