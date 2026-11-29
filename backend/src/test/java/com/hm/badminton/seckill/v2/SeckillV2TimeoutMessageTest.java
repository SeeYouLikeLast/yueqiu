package com.hm.badminton.seckill.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.seckill.v2.mq.TimeoutOrderMessage;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SeckillV2TimeoutMessageTest {
    @Test void messageUsesStableEventAndStringIdAndRejectsCorruption() {
        var message=new TimeoutOrderMessage("10",1791857700000L,1791857729000L);
        var codec=new TimeoutOrderMessage.Codec(new ObjectMapper());
        String body=codec.encode(message);
        assertThat(body).contains("\"eventId\":\"timeout:10\"").contains("\"orderId\":\"10\"");
        assertThat(codec.decode(body)).isEqualTo(message);
        assertThat(codec.decode(body.replace("\"traceId\":\"10\"","\"traceId\":\"independent-correlation\""))).isEqualTo(message);
        assertThatThrownBy(()->codec.decode(body.replace("\"traceId\":\"10\"","\"traceId\":\" \""))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codec.decode(body.replace("timeout:10","timeout:11")))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
