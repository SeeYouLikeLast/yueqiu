package com.hm.badminton.seckill.v2.mq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.seckill.v2.support.SeckillV2Ids;

/** MQ3 carries identity only; recipient and rendered content stay in MySQL. */
public record PaidMailMessage(String taskId,String orderId,long occurredAt) {
    public PaidMailMessage {
        if(!decimal(taskId)||!decimal(orderId)||occurredAt<=0)throw new IllegalArgumentException("invalid mail identity");
        try {Long.parseLong(taskId);Long.parseLong(orderId);}catch(NumberFormatException e){throw new IllegalArgumentException("mail ID overflow",e);}
    }
    private static boolean decimal(String value){return value!=null && value.matches("[1-9][0-9]*");}
    public long numericTaskId(){return Long.parseLong(taskId);}
    public long numericOrderId(){return Long.parseLong(orderId);}
    public String eventId(){return SeckillV2Ids.paidMailEvent(numericOrderId());}
    public static final class Codec {
        private final ObjectMapper json;
        public Codec(ObjectMapper json){this.json=json;}
        public String encode(PaidMailMessage message){
            try{return json.writeValueAsString(new Envelope(1,message.eventId(),"PAID_MAIL",message.occurredAt(),message.taskId(),new Data(message.taskId(),message.orderId())));}
            catch(Exception e){throw new IllegalArgumentException("cannot encode MQ3",e);}
        }
        public PaidMailMessage decode(String payload){
            try {
                JsonNode root=json.readTree(payload);
                if(root==null||!root.path("schemaVersion").isIntegralNumber()||root.path("schemaVersion").asInt()!=1||
                    !"PAID_MAIL".equals(root.path("eventType").asText())||!root.path("eventId").isTextual()||
                    !root.path("traceId").isTextual()||!root.path("occurredAt").isIntegralNumber()||
                    !root.path("data").isObject()||!root.path("data").path("taskId").isTextual()||
                    !root.path("data").path("orderId").isTextual()||root.path("data").size()!=2)
                    throw new IllegalArgumentException("invalid MQ3 envelope");
                var message=new PaidMailMessage(root.path("data").path("taskId").asText(),root.path("data").path("orderId").asText(),root.path("occurredAt").asLong());
                // 1、traceId 只用于关联日志；业务身份由 eventId 与 taskId/orderId 约束，不要求两者相等。
                if(!message.eventId().equals(root.path("eventId").asText()))
                    throw new IllegalArgumentException("MQ3 identity conflict");
                return message;
            }catch(IllegalArgumentException e){throw e;}
             catch(Exception e){throw new IllegalArgumentException("invalid MQ3",e);}
        }
        private record Data(String taskId,String orderId) {}
        private record Envelope(int schemaVersion,String eventId,String eventType,long occurredAt,String traceId,Data data) {}
    }
}
