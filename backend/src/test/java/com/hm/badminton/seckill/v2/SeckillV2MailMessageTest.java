package com.hm.badminton.seckill.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.seckill.v2.mq.PaidMailMessage;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SeckillV2MailMessageTest {
    @Test void independentTraceIdFromApprovedWireExampleStillDeliversSameTaskIdentity() {
        String wire="{\"schemaVersion\":1,\"eventId\":\"paid-mail:900001:v1\",\"eventType\":\"PAID_MAIL\",\"occurredAt\":1791856860000,\"traceId\":\"trace-example\",\"data\":{\"taskId\":\"800001\",\"orderId\":\"900001\"}}";
        var message=new PaidMailMessage.Codec(new ObjectMapper()).decode(wire);
        assertThat(message.taskId()).isEqualTo("800001");
        assertThat(message.orderId()).isEqualTo("900001");
        assertThat(message.eventId()).isEqualTo("paid-mail:900001:v1");
        assertThat(message.occurredAt()).isEqualTo(1791856860000L);
    }
}
