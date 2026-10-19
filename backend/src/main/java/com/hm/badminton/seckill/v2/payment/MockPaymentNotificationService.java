package com.hm.badminton.seckill.v2.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.seckill.v2.support.SeckillV2Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class MockPaymentNotificationService {
    private record Due(String paymentNo,String tradeNo,String eventId,String amount,String currency,LocalDateTime paidAt){}
    private final JdbcTemplate jdbc;private final ObjectMapper json;private final SeckillV2Clock clock;
    @org.springframework.beans.factory.annotation.Autowired
    private com.hm.badminton.config.SeckillV2Properties properties=new com.hm.badminton.config.SeckillV2Properties();
    private final PaymentCallbackSignature signature;private final SeckillV2CallbackService callback;
    private final SeckillV2RecoveryLedger recovery;
    public MockPaymentNotificationService(JdbcTemplate jdbc,ObjectMapper json,SeckillV2Clock clock,
        PaymentCallbackSignature signature,SeckillV2CallbackService callback,SeckillV2RecoveryLedger recovery){
        this.jdbc=jdbc;this.json=json;this.clock=clock;this.signature=signature;this.callback=callback;this.recovery=recovery;
    }
    @Scheduled(fixedDelayString="${hm.seckill-v2.recovery-scan-millis:5000}")
    public void scheduled(){deliverDue(properties.getBatchSize());}
    public void deliverDue(int limit){
        LocalDateTime now=clock.utcNow();
        List<Due> due=jdbc.query("select merchant_payment_no,provider_trade_no,callback_event_id,amount,currency,paid_at "+
            "from mock_payment_v2 where status='SUCCESS' and notify_state in ('PENDING','INFLIGHT') "+
            "and (next_notify_at is null or next_notify_at<=?) and (lease_until is null or lease_until<=?) order by merchant_payment_no limit ?",
            (rs,n)->new Due(rs.getString(1),rs.getString(2),rs.getString(3),rs.getBigDecimal(4).toPlainString(),
                rs.getString(5),rs.getObject(6,LocalDateTime.class)),now,now,limit);
        for(Due row:due){
            String token=UUID.randomUUID().toString();
            if(jdbc.update("update mock_payment_v2 set notify_state='INFLIGHT',lease_token=?,lease_until=?,notify_attempts=notify_attempts+1,updated_at=? "+
                "where merchant_payment_no=? and status='SUCCESS' and notify_state in ('PENDING','INFLIGHT') and (lease_until is null or lease_until<=?)",
                token,now.plusSeconds(30),now,row.paymentNo(),now)!=1)continue;
            try {
                byte[] body=json.writeValueAsBytes(Map.of("eventId",row.eventId(),"merchantPaymentNo",row.paymentNo(),
                    "providerTradeNo",row.tradeNo(),"amount",row.amount(),"currency",row.currency(),
                    "status","SUCCESS","paidAt",SeckillV2Clock.toInstant(row.paidAt()).toEpochMilli()));
                long seconds=clock.now().getEpochSecond();String nonce=UUID.randomUUID().toString();
                String path="/internal/seckill/v2/payment-notifications";
                // 1、每次重投用新时间/nonce签名同一 eventId，回调服务统一验签和核实渠道事实。
                callback.notify(signature.keyId(),Long.toString(seconds),nonce,signature.sign(seconds,nonce,"POST",path,body),body);
                jdbc.update("update mock_payment_v2 set notify_state='ACKED',lease_token=null,lease_until=null,updated_at=? where merchant_payment_no=? and lease_token=?",
                    clock.utcNow(),row.paymentNo(),token);
                recovery.resolved("payment-notify:"+row.paymentNo());
            } catch(Exception e){
                recovery.defer("payment-notify:"+row.paymentNo(),"PAYMENT",row.paymentNo(),"NOTIFY_PENDING",
                    "PAYMENT_NOTIFY_FAILED",next->{
                    if(jdbc.update("update mock_payment_v2 set notify_state='PENDING',next_notify_at=?,lease_token=null,lease_until=null,updated_at=? where merchant_payment_no=? and lease_token=?",
                        next,clock.utcNow(),row.paymentNo(),token)!=1)throw new IllegalStateException("payment notification lease changed");
                });
            }
        }
    }
}
