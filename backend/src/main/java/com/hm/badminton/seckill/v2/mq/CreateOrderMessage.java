package com.hm.badminton.seckill.v2.mq;
import com.hm.badminton.seckill.v2.model.CnyAmount;
import java.math.BigDecimal;
import java.util.UUID;
public record CreateOrderMessage(String requestId,String orderId,String userId,int type,String activityId,
    String productId,String inventoryId,int quantity,String amount,String currency,long admittedAt,long admissionExpireAt,
    long epoch,String payloadHash) {
    public CreateOrderMessage {
        if(requestId==null || !UUID.fromString(requestId).toString().equals(requestId) ||
          (type!=1 && type!=2) || quantity!=1 || !"CNY".equals(currency) || admittedAt<0 ||
          admissionExpireAt<=admittedAt || admissionExpireAt-admittedAt>300000 || epoch<=0 ||
          payloadHash==null || !payloadHash.matches("[0-9a-f]{64}") ||
          amount==null || !amount.matches("[0-9]+\\.[0-9]{2}")) throw new IllegalArgumentException("invalid create message");
        positive(orderId); positive(userId); positive(activityId); positive(productId);
        if(type==1) positive(inventoryId); else if(inventoryId!=null) throw new IllegalArgumentException("equipment inventory");
        new CnyAmount(new BigDecimal(amount));
    }
    public static long positive(String id) {
        if(id==null || !id.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException("positive string ID required");
        long value=Long.parseLong(id); if(value<=0) throw new IllegalArgumentException("ID overflow"); return value;
    }
    public String eventId() { return "create:"+requestId; }
}
