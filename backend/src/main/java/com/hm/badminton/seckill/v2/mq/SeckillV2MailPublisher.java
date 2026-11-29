package com.hm.badminton.seckill.v2.mq;

/** A broker result cannot be treated as proof of SMTP delivery. */
public interface SeckillV2MailPublisher {
    enum State { ACK, UNKNOWN }
    State send(PaidMailMessage message);
}
