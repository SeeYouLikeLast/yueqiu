package com.hm.badminton.seckill.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.config.SeckillV2Properties;
import com.hm.badminton.seckill.v2.mq.*;
import com.hm.badminton.seckill.v2.support.*;
import java.time.Clock;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import static org.assertj.core.api.Assertions.*;

class SeckillV2MailConsumerTest {
    JdbcTemplate jdbc;SeckillV2MailConsumer consumer;PaidMailMessage.Codec codec;
    @BeforeEach void setup() throws Exception {
        jdbc=SeckillV2SchemaTest.database();var json=new ObjectMapper();codec=new PaidMailMessage.Codec(json);
        var quarantine=new SeckillV2MessageQuarantine(jdbc,new SeckillV2IdAllocator(jdbc,new DataSourceTransactionManager(jdbc.getDataSource())));
        var gateway=new SeckillV2MailGateway(){
            public boolean configured(){return true;}
            public String send(Mail mail){throw new AssertionError("identity mismatch must not send");}
        };
        var service=new SeckillV2MailService(jdbc,new SeckillV2Clock(Clock.systemUTC()),new SeckillV2Properties(),
            message->SeckillV2MailPublisher.State.ACK,gateway);
        consumer=new SeckillV2MailConsumer(json,service,quarantine);
    }
    @AfterAll static void cleanup(){SeckillV2SchemaTest.cleanupMysql();}
    @Test void wireContractCarriesOnlyStringIdsAndQuarantinesMalformedOrMissingTask(){
        var message=new PaidMailMessage("100","10",1791856860000L);
        String payload=codec.encode(message);
        assertThat(payload).contains("\"eventType\":\"PAID_MAIL\"").contains("\"taskId\":\"100\"")
            .contains("\"orderId\":\"10\"").doesNotContain("recipient","body");
        consumer.onMessage(payload.replace("\"taskId\":\"100\"","\"taskId\":100"));
        consumer.onMessage(payload);
        consumer.onMessage("{\"recipient\":\"secret@example.test\",\"password\":\"dont-store-me\"}");
        assertThat(jdbc.queryForObject("select count(*) from seckill_recovery_task where kind='MAIL' and status='MANUAL'",Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForList("select last_error_code from seckill_recovery_task where kind='MAIL'",String.class))
            .containsExactlyInAnyOrder("MALFORMED_MESSAGE","MALFORMED_MESSAGE","MAIL_IDENTITY_CONFLICT");
        assertThat(jdbc.queryForList("select payload from seckill_recovery_task where kind='MAIL'",String.class).toString())
            .doesNotContain("secret@example.test","dont-store-me");
    }
}
