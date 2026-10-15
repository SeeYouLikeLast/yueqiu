package com.hm.badminton.seckill.v2;

import com.hm.badminton.config.SeckillV2Properties;
import com.hm.badminton.seckill.v2.mq.*;
import com.hm.badminton.seckill.v2.support.SeckillV2Clock;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.*;

class SeckillV2MailServiceTest {
    private JdbcTemplate jdbc;
    private MutableClock time;
    private FakeGateway gateway;
    private FakePublisher publisher;
    private SeckillV2MailService service;
    private SeckillV2Properties settings;

    @BeforeEach void setup() throws Exception {
        jdbc=SeckillV2SchemaTest.database();
        time=new MutableClock();gateway=new FakeGateway();publisher=new FakePublisher();settings=new SeckillV2Properties();
        service=new SeckillV2MailService(jdbc,new SeckillV2Clock(time),settings,publisher,gateway);
        insertTask(100,"WAITING","PENDING","buyer@example.test");
    }
    @AfterAll static void cleanup(){SeckillV2SchemaTest.cleanupMysql();}
    private void insertTask(long id,String delivery,String publish,String recipient){
        var now=LocalDateTime.ofInstant(time.instant(),ZoneOffset.UTC);
        jdbc.update("insert into seckill_mail_task(id,event_id,event_type,order_id,user_id,recipient,subject,template_code,template_version,template_data,publish_state,delivery_state,next_publish_at,created_at,updated_at) "+
            "values(?,?,'PAID_MAIL',10,1,?,'付款成功','SECKILL_PAID',1,?, ?,?,?,?,?)",
            id,"paid-mail:10:v1",recipient,"{\"orderNo\":\"SK10\",\"productName\":\"Racket\",\"amount\":\"99.00\",\"currency\":\"CNY\",\"paidAt\":\"2026-10-15T00:00:00\"}",publish,delivery,now,now,now);
    }
    private String value(String column){return jdbc.queryForObject("select "+column+" from seckill_mail_task where id=100",String.class);}
    private int number(String column){return jdbc.queryForObject("select "+column+" from seckill_mail_task where id=100",Integer.class);}
    private PaidMailMessage message(){return new PaidMailMessage("100","10",time.instant().toEpochMilli());}

    @Test void brokerAckDoesNotOverwriteDeliveryCompletedDuringPublish() {
        publisher.afterSend=()->service.deliver(message());
        service.dispatchDue(10);
        assertThat(value("publish_state")).isEqualTo("PUBLISHED");
        assertThat(value("delivery_state")).isEqualTo("SENT");
        assertThat(number("send_attempts")).isEqualTo(1);
        assertThat(gateway.sent).containsExactly(100L);
        service.deliver(message());
        assertThat(gateway.sent).containsExactly(100L);
    }
    @Test void skippedTaskIsNeverPublishedDespitePendingDefault() {
        jdbc.update("update seckill_mail_task set delivery_state='SKIPPED',recipient=null,next_publish_at=null where id=100");
        service.dispatchDue(10);
        assertThat(publisher.sent).isEmpty();
        assertThat(number("publish_attempts")).isZero();
    }
    @Test void publishAckCannotClearConsumersSmtpDiagnostic() {
        gateway.configured=false;
        publisher.afterSend=()->service.deliver(message());
        service.dispatchDue(10);
        assertThat(value("publish_state")).isEqualTo("PUBLISHED");
        assertThat(value("delivery_state")).isEqualTo("WAITING");
        assertThat(value("last_error_code")).isEqualTo("SMTP_UNCONFIGURED");
    }
    @Test void uncertainBrokerPublishCannotAttachErrorToAlreadySentMail() {
        publisher.result=SeckillV2MailPublisher.State.UNKNOWN;
        publisher.afterSend=()->service.deliver(message());
        service.dispatchDue(10);
        assertThat(value("delivery_state")).isEqualTo("SENT");
        assertThat(value("last_error_code")).isNull();
    }
    @Test void transientFailureUsesSameTaskAfterBackoffAndStopsAtEightAttempts() {
        gateway.failure=new SeckillV2MailGateway.Transient("SMTP_4XX");
        for(int attempt=1;attempt<=8;attempt++) {
            service.deliver(message());
            assertThat(number("send_attempts")).isEqualTo(attempt);
            assertThat(value("delivery_state")).isEqualTo(attempt==8?"FAILED":"RETRY");
            if(attempt<8) {
                var due=jdbc.queryForObject("select next_send_at from seckill_mail_task where id=100",LocalDateTime.class);
                assertThat(due).isBetween(LocalDateTime.ofInstant(time.instant(),ZoneOffset.UTC).plusSeconds(1L<<(attempt-1)),
                    LocalDateTime.ofInstant(time.instant(),ZoneOffset.UTC).plusSeconds(1L<<(attempt-1)).plusSeconds(1));
                time.at=due.toInstant(ZoneOffset.UTC).plusMillis(1);
            }
        }
        service.deliver(message());
        assertThat(number("send_attempts")).isEqualTo(8);
    }
    @Test void ambiguousAcceptanceAndExpiredSendingLeaseBecomeManualUnknown() {
        gateway.failure=new SeckillV2MailGateway.Ambiguous("SMTP_RESPONSE_UNKNOWN");
        service.deliver(message());
        assertThat(value("delivery_state")).isEqualTo("UNKNOWN");
        service.deliver(message());
        assertThat(gateway.sent).containsExactly(100L);
        jdbc.update("update seckill_mail_task set delivery_state='SENDING',send_lease_token='lost',send_lease_until=? where id=100",
            LocalDateTime.ofInstant(time.instant(),ZoneOffset.UTC).minusSeconds(1));
        service.recoverDue(10);
        assertThat(value("delivery_state")).isEqualTo("UNKNOWN");
    }
    @Test void unconfiguredSmtpLeavesWaitingBacklogAndDoesNotSend() {
        gateway.configured=false;
        service.deliver(message());
        assertThat(value("delivery_state")).isEqualTo("WAITING");
        assertThat(value("last_error_code")).isEqualTo("SMTP_UNCONFIGURED");
        assertThat(number("send_attempts")).isZero();
        assertThat(gateway.sent).isEmpty();
    }
    @Test void permanentRejectionFailsOnceAndDelayedDuplicateCannotResend() {
        gateway.failure=new SeckillV2MailGateway.Permanent("SMTP_5XX");
        service.deliver(message());
        time.at=time.at.plusSeconds(300);
        service.deliver(message());service.dispatchDue(10);
        assertThat(value("delivery_state")).isEqualTo("FAILED");
        assertThat(value("last_error_code")).isEqualTo("SMTP_5XX");
        assertThat(number("send_attempts")).isEqualTo(1);
        assertThat(publisher.sent).isEmpty();
    }
    @Test void brokerUnknownRetriesIdenticalEventAndCapsExponentialDelay() {
        publisher.result=SeckillV2MailPublisher.State.UNKNOWN;
        for(int attempt=1;attempt<=11;attempt++) {
            service.dispatchDue(10);
            assertThat(number("publish_attempts")).isEqualTo(attempt);
            var due=jdbc.queryForObject("select next_publish_at from seckill_mail_task where id=100",LocalDateTime.class);
            long seconds=Math.min(300,1L<<(attempt-1));
            assertThat(due).isBetween(LocalDateTime.ofInstant(time.instant(),ZoneOffset.UTC).plusSeconds(seconds),
                LocalDateTime.ofInstant(time.instant(),ZoneOffset.UTC).plusSeconds(seconds+1));
            time.at=due.toInstant(ZoneOffset.UTC).plusMillis(1);
        }
        assertThat(publisher.sent).allSatisfy(sent->assertThat(sent.eventId()).isEqualTo("paid-mail:10:v1"));
        assertThat(publisher.sent).hasSize(11);
    }
    @Test void expiredPublisherCannotUndoTheNewOwnersAck() {
        publisher.result=SeckillV2MailPublisher.State.UNKNOWN;
        publisher.afterSend=()->{
            publisher.afterSend=()->{};publisher.result=SeckillV2MailPublisher.State.ACK;
            time.at=time.at.plusSeconds(31);
            service.dispatchDue(10);
        };
        service.dispatchDue(10);
        assertThat(value("publish_state")).isEqualTo("PUBLISHED");
        assertThat(number("publish_attempts")).isEqualTo(2);
        assertThat(jdbc.queryForObject("select next_publish_at from seckill_mail_task where id=100",LocalDateTime.class)).isNull();
    }
    @Test void publishedWaitingTaskRedrivesAfterSixtySecondsUsingSameIdentity() {
        service.dispatchDue(10);
        time.at=time.at.plusSeconds(59);
        service.dispatchDue(10);
        assertThat(publisher.sent).hasSize(1);
        time.at=time.at.plusSeconds(1);
        service.dispatchDue(10);
        assertThat(publisher.sent).hasSize(2).allSatisfy(sent->assertThat(sent.eventId()).isEqualTo("paid-mail:10:v1"));
    }
    @Test void databaseFailureAfterSmtpAcceptanceNeverCausesBlindSecondSend() {
        jdbc.execute("alter table seckill_mail_task add constraint reject_sent check(delivery_state <> 'SENT')");
        assertThatThrownBy(()->service.deliver(message())).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(value("delivery_state")).isEqualTo("SENDING");
        service.deliver(message());
        assertThat(gateway.sent).containsExactly(100L);
        time.at=time.at.plusSeconds(60);
        service.recoverDue(10);
        service.deliver(message());
        assertThat(value("delivery_state")).isEqualTo("UNKNOWN");
        assertThat(gateway.sent).containsExactly(100L);
    }
    @Test void preexistingRetryAtAttemptCapFailsWithoutNinthSmtpCall() {
        jdbc.update("update seckill_mail_task set delivery_state='RETRY',send_attempts=8 where id=100");
        service.deliver(message());
        assertThat(value("delivery_state")).isEqualTo("FAILED");
        assertThat(number("send_attempts")).isEqualTo(8);
        assertThat(gateway.sent).isEmpty();
    }
    @Test void staleSendOwnerCannotMarkAcceptedAfterLeaseOwnershipChanges() {
        gateway.afterSend=()->jdbc.update("update seckill_mail_task set send_lease_token='new-owner' where id=100");
        service.deliver(message());
        assertThat(value("delivery_state")).isEqualTo("SENDING");
        assertThat(value("send_lease_token")).isEqualTo("new-owner");
        time.at=time.at.plusSeconds(60);
        service.recoverDue(10);
        assertThat(value("delivery_state")).isEqualTo("UNKNOWN");
        assertThat(gateway.sent).containsExactly(100L);
    }
    private static final class FakePublisher implements SeckillV2MailPublisher {
        final List<PaidMailMessage> sent=new ArrayList<>();Runnable afterSend=()->{};State result=State.ACK;
        public State send(PaidMailMessage message){sent.add(message);State own=result;afterSend.run();return own;}
    }
    private static final class FakeGateway implements SeckillV2MailGateway {
        boolean configured=true;RuntimeException failure;Runnable afterSend=()->{};final List<Long> sent=new ArrayList<>();
        public boolean configured(){return configured;}
        public String send(SeckillV2MailGateway.Mail mail){sent.add(mail.taskId());afterSend.run();if(failure!=null)throw failure;return "provider-100";}
    }
    private static final class MutableClock extends Clock {
        Instant at=Instant.parse("2026-10-15T00:00:00Z");
        public ZoneId getZone(){return ZoneOffset.UTC;}
        public Clock withZone(ZoneId zone){return this;}
        public Instant instant(){return at;}
    }
}
