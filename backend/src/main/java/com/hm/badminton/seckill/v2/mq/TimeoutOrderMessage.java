package com.hm.badminton.seckill.v2.mq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.seckill.v2.support.SeckillV2Ids;

/** MQ2 snapshot; database status and deadline remain authoritative on consumption. */
public record TimeoutOrderMessage(String orderId,long payExpireAt,long closeCheckAt) {
    public TimeoutOrderMessage {
        if(orderId==null || !orderId.matches("[1-9][0-9]*") || payExpireAt<=0 || closeCheckAt<payExpireAt)
            throw new IllegalArgumentException("invalid timeout message");
    }
    public long numericOrderId(){return Long.parseLong(orderId);}
    public String eventId(){return SeckillV2Ids.timeoutEvent(numericOrderId());}
    public static final class Codec {
        private final ObjectMapper json;
        public Codec(ObjectMapper json){this.json=json;}
        public String encode(TimeoutOrderMessage message){
            try{return json.writeValueAsString(new Envelope(1,message.eventId(),"ORDER_TIMEOUT",message.payExpireAt(),message.orderId(),message));}
            catch(Exception e){throw new IllegalArgumentException("cannot encode MQ2",e);}
        }
        public TimeoutOrderMessage decode(String payload){
            try {
                JsonNode node=json.readTree(payload),data=node.path("data");
                if(node.path("schemaVersion").asInt()!=1 || !"ORDER_TIMEOUT".equals(node.path("eventType").asText()) ||
                    !node.path("traceId").isTextual() || node.path("traceId").asText().isBlank() ||
                    !data.path("orderId").isTextual() || !data.path("payExpireAt").isIntegralNumber() ||
                    !data.path("closeCheckAt").isIntegralNumber())throw new IllegalArgumentException("invalid MQ2 envelope");
                var message=new TimeoutOrderMessage(data.path("orderId").asText(),data.path("payExpireAt").asLong(),data.path("closeCheckAt").asLong());
                if(!message.eventId().equals(node.path("eventId").asText()))
                    throw new IllegalArgumentException("MQ2 identity conflict");
                return message;
            } catch(IllegalArgumentException e){throw e;}
              catch(Exception e){throw new IllegalArgumentException("invalid MQ2",e);}
        }
        private record Envelope(int schemaVersion,String eventId,String eventType,long occurredAt,String traceId,TimeoutOrderMessage data){}
    }
}
