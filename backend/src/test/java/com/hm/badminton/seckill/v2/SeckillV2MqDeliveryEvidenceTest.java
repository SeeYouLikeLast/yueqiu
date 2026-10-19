package com.hm.badminton.seckill.v2;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;

class SeckillV2MqDeliveryEvidenceTest {
    @ParameterizedTest @ValueSource(strings={"create:request","paid-mail:10:v1"})
    void onlyTheNewPublicationMessageAckCanProveDuplicateConsumption(String event) {
        var evidence=new SeckillV2MqDeliveryEvidence();
        String original="client-original",duplicate="client-duplicate";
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
