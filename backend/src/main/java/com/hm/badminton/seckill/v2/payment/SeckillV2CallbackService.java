package com.hm.badminton.seckill.v2.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.seckill.v2.support.SeckillV2Clock;
import com.hm.badminton.seckill.v2.mq.SeckillV2MessageQuarantine;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2CallbackService {
    private final ObjectMapper json;private final PaymentCallbackSignature signature;
    private final MockPaymentService provider;private final SeckillV2PaymentService payments;
    private final SeckillV2MessageQuarantine quarantine;
    public SeckillV2CallbackService(ObjectMapper json,PaymentCallbackSignature signature,MockPaymentService provider,SeckillV2PaymentService payments){
        this(json,signature,provider,payments,null);
    }
    @Autowired public SeckillV2CallbackService(ObjectMapper json,PaymentCallbackSignature signature,MockPaymentService provider,
        SeckillV2PaymentService payments,SeckillV2MessageQuarantine quarantine){
        this.json=json;this.signature=signature;this.provider=provider;this.payments=payments;this.quarantine=quarantine;
    }
    public String notify(String keyId,String timestamp,String nonce,String hmac,byte[] rawBody) {
        String path="/internal/seckill/v2/payment-notifications";
        // 1、先对原始字节和固定后端路径验签，再解析任何业务字段；无浏览器 token。
        if(!signature.verify(keyId,timestamp,nonce,hmac,"POST",path,rawBody)) throw new SecurityException("invalid payment callback signature");
        try {
            JsonNode body=json.readTree(rawBody);
            if(body==null || !body.isObject() || !body.path("eventId").isTextual() ||
                !body.path("merchantPaymentNo").isTextual() || !body.path("providerTradeNo").isTextual() ||
                !body.path("amount").isTextual() || !body.path("currency").isTextual() ||
                !"SUCCESS".equals(body.path("status").asText()) || !body.path("paidAt").isIntegralNumber())
                throw new IllegalArgumentException("invalid callback body");
            var fact=provider.query(body.path("merchantPaymentNo").asText());
            if(fact==null || !"SUCCESS".equals(fact.status()) || !Objects.equals(fact.callbackEventId(),body.path("eventId").asText()) ||
                !Objects.equals(fact.providerTradeNo(),body.path("providerTradeNo").asText()) ||
                fact.amount().compareTo(new BigDecimal(body.path("amount").asText()))!=0 ||
                !Objects.equals(fact.currency(),body.path("currency").asText()) ||
                SeckillV2Clock.toInstant(fact.paidAt()).toEpochMilli()!=body.path("paidAt").asLong())
                throw conflict(rawBody);
            return payments.confirmTrusted(fact);
        } catch(RuntimeException e){throw e;}
          catch(Exception e){throw new IllegalArgumentException("invalid callback body",e);}
    }
    private IllegalStateException conflict(byte[] rawBody){
        if(quarantine!=null){
            try{
                // 2、仅持久化原文摘要和人工告警，不把回调原文、密钥或用户信息写入恢复任务。
                String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rawBody));
                quarantine.persist(digest,"PAYMENT_FACT_CONFLICT","PAYMENT");
            }catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException("callback digest unavailable",e);}
        }
        return new IllegalStateException("payment callback fact conflict");
    }
}
