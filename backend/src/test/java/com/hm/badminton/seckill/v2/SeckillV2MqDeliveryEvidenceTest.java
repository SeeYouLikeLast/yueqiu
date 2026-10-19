package com.hm.badminton.seckill.v2;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SeckillV2MqDeliveryEvidenceTest {
    @Test void onlyTheNewPublicationMessageAckCanProveDuplicateConsumption() {
        var evidence=new SeckillV2MqDeliveryEvidence();
        String event="create:request",original="client-original",duplicate="client-duplicate";
        evidence.publication(event,original);
        long beforeDuplicate=evidence.checkpoint();
        // The original transaction can commit before its consume-hook ACK is recorded.
        evidence.consumption(event,original,true);
        evidence.publication(event,duplicate);
        assertThat(evidence.publicationAfter(beforeDuplicate,event)).contains(duplicate);
        assertThat(evidence.acknowledgedAfter(beforeDuplicate,event,duplicate)).isFalse();
        evidence.consumption(event,duplicate,false);
        evidence.consumption("create:other",duplicate,true);
        assertThat(evidence.acknowledgedAfter(beforeDuplicate,event,duplicate)).isFalse();
        evidence.consumption(event,duplicate,true);
        assertThat(evidence.acknowledgedAfter(beforeDuplicate,event,duplicate)).isTrue();
        assertThat(evidence.acknowledgedAfter(evidence.checkpoint(),event,duplicate)).isFalse();
    }
}
