package com.hm.badminton.seckill.v2.payment;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Exact raw-body SHA-256/HMAC-SHA256 protocol for the mock provider callback. */
public final class PaymentCallbackSignature {
    private final String keyId; private final byte[] secret; private final Clock clock;
    public PaymentCallbackSignature(String keyId,String secret,Clock clock) {
        if(keyId==null || keyId.isBlank() || secret==null || secret.isBlank())
            throw new IllegalStateException("mock payment callback key is not configured");
        this.keyId=keyId;this.secret=secret.getBytes(StandardCharsets.UTF_8);this.clock=clock;
    }
    public String keyId(){return keyId;}
    public String sign(long timestamp,String nonce,String method,String path,byte[] rawBody) {
        try {
            byte[] digest=MessageDigest.getInstance("SHA-256").digest(rawBody);
            String canonical=timestamp+"\n"+nonce+"\n"+method+"\n"+path+"\n"+HexFormat.of().formatHex(digest);
            Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(secret,"HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch(Exception e) {throw new IllegalStateException("cannot sign callback",e);}
    }
    public boolean verify(String suppliedKey,String timestamp,String nonce,String signature,String method,String path,byte[] rawBody) {
        if(!keyId.equals(suppliedKey) || rawBody==null || !"POST".equals(method) ||
            !"/internal/seckill/v2/payment-notifications".equals(path) || signature==null || !signature.matches("[0-9a-f]{64}"))
            return false;
        long seconds;
        try {seconds=Long.parseLong(timestamp);UUID.fromString(nonce);}
        catch(RuntimeException e){return false;}
        long current=clock.instant().getEpochSecond();
        if(seconds<current-300 || seconds>current+300)return false;
        byte[] expected=HexFormat.of().parseHex(sign(seconds,nonce,method,path,rawBody));
        byte[] actual=HexFormat.of().parseHex(signature);
        return MessageDigest.isEqual(expected,actual);
    }
}
