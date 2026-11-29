package com.hm.badminton.seckill.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.seckill.v2.mq.TimerProbeMessage;
import com.hm.badminton.seckill.v2.mq.TimeoutOrderMessage;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SeckillV2TimerProbeMessageTest {
    @Test void probeCannotBeDecodedAsBusinessTimeoutAndRequiresExactIdentity() {
        var json=new ObjectMapper();var probe=new TimerProbeMessage("00000000-0000-0000-0000-000000000001",1791857729000L);
        String body=new TimerProbeMessage.Codec(json).encode(probe);
        assertThat(new TimerProbeMessage.Codec(json).decode(body)).isEqualTo(probe);
        assertThatThrownBy(() -> new TimeoutOrderMessage.Codec(json).decode(body)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TimerProbeMessage.Codec(json).decode(body.replace("timer-probe:","timeout:")))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
