package com.hm.badminton.seckill.v2.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.InternetAddress;
import java.net.SocketTimeoutException;
import java.util.Map;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.mail.MailProperties;
import org.springframework.mail.MailException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import static org.assertj.core.api.Assertions.*;

class SeckillV2SmtpGatewayTest {
    @Test void smtpsTimeoutsApplyToPrivateSenderAndTemplateEscapesSnapshot() throws Exception {
        var settings=new MailProperties();settings.setHost("localhost");settings.setPort(465);settings.setProtocol("smtps");
        settings.setUsername("sender@example.test");settings.setPassword("test-only");
        var sender=new CapturingSender();
        var gateway=new SeckillV2SmtpGateway(settings,new ObjectMapper(),sender);
        String id=gateway.send(new SeckillV2MailGateway.Mail(100,"paid-mail:10:v1","buyer@example.test","付款成功",
            "{\"orderNo\":\"<b>SK10</b>\",\"productName\":\"<script>alert(1)</script>\",\"amount\":\"99.00\",\"currency\":\"CNY\",\"paidAt\":\"2026-10-15\"}"));
        assertThat(gateway.configured()).isTrue();
        assertThat(sender.getJavaMailProperties()).containsEntry("mail.smtps.connectiontimeout","10000")
            .containsEntry("mail.smtps.timeout","10000").containsEntry("mail.smtps.writetimeout","10000");
        assertThat(sender.getJavaMailProperties()).doesNotContainKey("mail.smtp.timeout");
        assertThat(id).isEqualTo("<paid-mail.10.v1@hm-seckill-v2>");
        assertThat(sender.saved.getHeader("Message-ID",null)).isEqualTo(id);
        String body=(String)sender.saved.getContent();
        assertThat(body).contains("&lt;script&gt;alert(1)&lt;/script&gt;","&lt;b&gt;SK10&lt;/b&gt;")
            .doesNotContain("<script>","<b>SK10</b>");
    }
    @Test void ambiguousTimeoutIsNeverClassifiedAsSafeRetry() {
        var settings=new MailProperties();settings.setHost("localhost");settings.setProtocol("smtp");
        settings.setUsername("sender@example.test");settings.setPassword("test-only");
        var sender=new CapturingSender();sender.failure=new MailSendException("timeout",new SocketTimeoutException());
        var gateway=new SeckillV2SmtpGateway(settings,new ObjectMapper(),sender);
        assertThatThrownBy(()->gateway.send(new SeckillV2MailGateway.Mail(100,"paid-mail:10:v1","buyer@example.test","付款成功",
            "{\"orderNo\":\"SK10\",\"productName\":\"Racket\",\"amount\":\"99.00\",\"currency\":\"CNY\",\"paidAt\":\"2026-10-15\"}")))
            .isInstanceOf(SeckillV2MailGateway.Ambiguous.class);
    }
    @Test void providerFourHundredAndFiveHundredRepliesAreClassifiedFromFailedMessageMap() throws Exception {
        var settings=new MailProperties();settings.setHost("localhost");settings.setProtocol("smtp");
        settings.setUsername("sender@example.test");settings.setPassword("test-only");
        var sender=new CapturingSender();var gateway=new SeckillV2SmtpGateway(settings,new ObjectMapper(),sender);
        var mail=new SeckillV2MailGateway.Mail(100,"paid-mail:10:v1","buyer@example.test","付款成功",
            "{\"orderNo\":\"SK10\",\"productName\":\"Racket\",\"amount\":\"99.00\",\"currency\":\"CNY\",\"paidAt\":\"2026-10-15\"}");
        sender.failure=new MailSendException(Map.of("mail",new SMTPAddressFailedException(new InternetAddress("buyer@example.test"),"RCPT TO",450,"unavailable")));
        assertThatThrownBy(()->gateway.send(mail)).isInstanceOf(SeckillV2MailGateway.Transient.class);
        sender.failure=new MailSendException(Map.of("mail",new SMTPAddressFailedException(new InternetAddress("buyer@example.test"),"RCPT TO",550,"invalid")));
        assertThatThrownBy(()->gateway.send(mail)).isInstanceOf(SeckillV2MailGateway.Permanent.class);
    }
    private static final class CapturingSender extends JavaMailSenderImpl {
        MimeMessage saved;MailException failure;
        @Override public void send(MimeMessage message) throws MailException {
            if(failure!=null)throw failure;
            try {saved=message;message.saveChanges();}
            catch(Exception e){throw new MailSendException("capture failed",e);}
        }
    }
}
