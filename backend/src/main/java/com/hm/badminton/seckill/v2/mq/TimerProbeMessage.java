package com.hm.badminton.seckill.v2.mq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;

/** Diagnostic timer envelope with no order ID or business action. */
public record TimerProbeMessage(String probeId,long dueAt) {
    public TimerProbeMessage {UUID.fromString(probeId);if(dueAt<=0)throw new IllegalArgumentException("invalid probe time");}
    public String eventId(){return "timer-probe:"+probeId;}
    public static final class Codec {
        private final ObjectMapper json;
        public Codec(ObjectMapper json){this.json=json;}
        public String encode(TimerProbeMessage probe){
            try{return json.writeValueAsString(new Envelope(1,probe.eventId(),"TIMER_PROBE",System.currentTimeMillis(),probe.probeId(),probe));}
            catch(Exception e){throw new IllegalArgumentException("cannot encode timer probe",e);}
        }
        public boolean isProbe(String payload){
            try{JsonNode node=json.readTree(payload);if(node==null || !"TIMER_PROBE".equals(node.path("eventType").asText()))return false;decode(payload);return true;}
            catch(IllegalArgumentException e){throw e;}
            catch(Exception e){return false;}
        }
        public TimerProbeMessage decode(String payload){
            try{
                JsonNode root=json.readTree(payload),data=root.path("data");
                if(root.path("schemaVersion").asInt()!=1 || !"TIMER_PROBE".equals(root.path("eventType").asText()) ||
                    !root.path("occurredAt").isIntegralNumber() || !data.path("probeId").isTextual() || !data.path("dueAt").isIntegralNumber())
                    throw new IllegalArgumentException("invalid timer probe envelope");
                var probe=new TimerProbeMessage(data.path("probeId").asText(),data.path("dueAt").asLong());
                if(!probe.eventId().equals(root.path("eventId").asText()) || !probe.probeId().equals(root.path("traceId").asText()))
                    throw new IllegalArgumentException("timer probe identity conflict");
                return probe;
            }catch(IllegalArgumentException e){throw e;}
             catch(Exception e){throw new IllegalArgumentException("invalid timer probe",e);}
        }
        private record Envelope(int schemaVersion,String eventId,String eventType,long occurredAt,String traceId,TimerProbeMessage data){}
    }
}
