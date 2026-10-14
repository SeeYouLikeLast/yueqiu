package com.hm.badminton.seckill.v2.mq;

public interface SeckillV2TimeoutPublisher {
    enum State {ACK,UNKNOWN}
    State send(TimeoutOrderMessage message);
}
