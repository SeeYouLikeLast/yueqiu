package com.hm.badminton.seckill.v2.mq;

/** SMTP boundary, isolated from the login-code sender. */
public interface SeckillV2MailGateway {
    record Mail(long taskId,String eventId,String recipient,String subject,String templateData) {}
    boolean configured();
    String send(Mail mail);
    final class Transient extends RuntimeException {
        private final String code;
        public Transient(String code){super(code);this.code=code;}
        public String code(){return code;}
    }
    final class Permanent extends RuntimeException {
        private final String code;
        public Permanent(String code){super(code);this.code=code;}
        public String code(){return code;}
    }
    final class Ambiguous extends RuntimeException {
        private final String code;
        public Ambiguous(String code){super(code);this.code=code;}
        public String code(){return code;}
    }
}
