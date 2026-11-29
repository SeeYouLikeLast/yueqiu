package com.hm.badminton.seckill.v2;

import com.hm.badminton.config.SeckillV2Properties;
import com.hm.badminton.seckill.v2.model.*;
import com.hm.badminton.seckill.v2.model.V2States.*;
import com.hm.badminton.seckill.v2.support.SeckillV2Clock;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.*;
import static org.assertj.core.api.Assertions.*;

class SeckillV2FoundationTest {
    @Test void stockAndMoneyRejectInvalidValues() {
        assertThatThrownBy(() -> new StockBalance(5,2,2,2)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StockBalance(0,-1,0,1)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new StockBalance(5,2,1,2).available()).isEqualTo(2);
        assertThat(new CnyAmount(new BigDecimal("99.9")).value()).isEqualByComparingTo("99.90");
        for (String value : new String[]{"-0.01", "1.001", "100000000.00"}) {
            assertThatThrownBy(() -> new CnyAmount(new BigDecimal(value))).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void terminalStatesCannotReleaseOrReviveResources() {
        assertThat(OrderState.WAIT_PAY.canTransitionTo(OrderState.PAID)).isTrue();
        assertThat(OrderState.CLOSING.canTransitionTo(OrderState.PAID)).isTrue();
        assertThat(OrderState.CLOSED.canTransitionTo(OrderState.PAID)).isFalse();
        assertThat(ReservationState.CONFIRMED.canTransitionTo(ReservationState.RELEASED)).isFalse();
        assertThat(ProviderState.CLOSED.canTransitionTo(ProviderState.CREATED)).isFalse();
        assertThat(DeliveryState.UNKNOWN.canTransitionTo(DeliveryState.SENDING)).isFalse();
    }

    @Test void propertiesDisabledByDefaultAndRejectUnsafeBounds() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            var p = new SeckillV2Properties();
            assertThat(p.isEnabled()).isFalse();
            assertThat(validator.validate(p)).isEmpty();
            p.setPayTimeoutMinutes(16);
            p.setCloseJitterMaxSeconds(31);
            p.setBatchSize(0);
            p.setMailSendLeaseSeconds(30);
            p.setEnabled(true);
            assertThat(validator.validate(p)).extracting(v -> v.getPropertyPath().toString())
                    .contains("payTimeoutMinutes", "closeJitterMaxSeconds", "batchSize", "mailSendLeaseSeconds", "mockSecretConfigured");
        }
    }

    @Test void clockTruncatesToDatabaseMillisecondsAndUsesUtcRegardlessOfHostZone() {
        var clock = new SeckillV2Clock(Clock.fixed(Instant.parse("2026-10-13T03:00:00.123456Z"), ZoneId.of("Asia/Shanghai")));
        assertThat(clock.now()).isEqualTo(Instant.parse("2026-10-13T03:00:00.123Z"));
        assertThat(clock.utcNow()).isEqualTo(LocalDateTime.parse("2026-10-13T03:00:00.123"));
    }
}
