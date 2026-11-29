package com.hm.badminton.seckill.v2;

import com.hm.badminton.seckill.v2.payment.PaymentCallbackSignature;
import java.nio.charset.StandardCharsets;
import java.time.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SeckillV2CallbackSignatureTest {
    @Test void rawBodyOrPathChangeAndExpiredTimestampInvalidateSignature() {
        long second=1_797_500_000L;
        var signer=new PaymentCallbackSignature("mock-v1","test-secret",Clock.fixed(Instant.ofEpochSecond(second),ZoneOffset.UTC));
        String nonce="00000000-0000-0000-0000-000000000001";
        byte[] body="{\"amount\":\"99.00\"}".getBytes(StandardCharsets.UTF_8);
        String path="/internal/seckill/v2/payment-notifications";
        String sig=signer.sign(second,nonce,"POST",path,body);
        assertThat(signer.verify("mock-v1",Long.toString(second),nonce,sig,"POST",path,body)).isTrue();
        assertThat(signer.verify("mock-v1",Long.toString(second),nonce,sig,"POST",path,"{\"amount\":\"99.01\"}".getBytes(StandardCharsets.UTF_8))).isFalse();
        assertThat(signer.verify("mock-v1",Long.toString(second),nonce,sig,"POST","/different",body)).isFalse();
        assertThat(signer.verify("mock-v1",Long.toString(second-301),nonce,sig,"POST",path,body)).isFalse();
        assertThat(signer.verify("wrong",Long.toString(second),nonce,sig,"POST",path,body)).isFalse();
    }
}
