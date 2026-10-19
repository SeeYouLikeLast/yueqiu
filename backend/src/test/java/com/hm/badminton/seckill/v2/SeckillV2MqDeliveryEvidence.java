package com.hm.badminton.seckill.v2;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/** Test-only transport evidence: event ID alone cannot distinguish a delayed original ACK. */
final class SeckillV2MqDeliveryEvidence {
    private record Publication(long sequence,String eventId,String messageId) {}
    private record Consumption(long sequence,String eventId,String messageId,boolean success) {}
    private final AtomicLong sequence=new AtomicLong();
    private final List<Publication> publications=new CopyOnWriteArrayList<>();
    private final List<Consumption> consumptions=new CopyOnWriteArrayList<>();
    long checkpoint(){return sequence.get();}
    void publication(String eventId,String messageId){publications.add(new Publication(sequence.incrementAndGet(),eventId,messageId));}
    void consumption(String eventId,String messageId,boolean success){consumptions.add(new Consumption(sequence.incrementAndGet(),eventId,messageId,success));}
    Optional<String> publicationAfter(long checkpoint,String eventId){
        return publications.stream().filter(p->p.sequence()>checkpoint&&p.eventId().equals(eventId)).map(Publication::messageId).findFirst();
    }
    boolean acknowledgedAfter(long checkpoint,String eventId,String messageId){
        return consumptions.stream().anyMatch(c->c.sequence()>checkpoint&&c.success()&&c.eventId().equals(eventId)&&messageId.equals(c.messageId()));
    }
}
