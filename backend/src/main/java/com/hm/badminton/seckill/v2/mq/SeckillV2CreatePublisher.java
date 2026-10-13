package com.hm.badminton.seckill.v2.mq;

public interface SeckillV2CreatePublisher {
    enum State { ACK, UNKNOWN }
    State send(CreateOrderMessage message);
}
