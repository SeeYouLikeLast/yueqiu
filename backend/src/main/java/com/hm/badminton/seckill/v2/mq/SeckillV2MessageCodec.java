package com.hm.badminton.seckill.v2.mq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

/** MQ1 uses one stable business event ID and string encoded external IDs. */
@Component
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2MessageCodec {
    private final ObjectMapper json;
    public SeckillV2MessageCodec(ObjectMapper json) { this.json = json; }
    public String encode(CreateOrderMessage message) {
        try {
            return json.writeValueAsString(new Envelope(1, message.eventId(), "CREATE_ORDER",
                message.admittedAt(), message.requestId(), message));
        } catch (Exception e) { throw new IllegalArgumentException("cannot encode MQ1", e); }
    }
    public CreateOrderMessage decode(String payload) {
        try {
            JsonNode root=json.readTree(payload);
            if(root==null || root.path("schemaVersion").asInt(-1)!=1 ||
                !"CREATE_ORDER".equals(root.path("eventType").asText()) || !root.path("eventId").isTextual() ||
                !root.path("traceId").isTextual() || !root.path("occurredAt").isIntegralNumber())
                throw new IllegalArgumentException("invalid MQ1 envelope");
            JsonNode data=root.path("data");
            for(String field: Set.of("requestId","orderId","userId","activityId","productId","amount","currency","payloadHash"))
                if(!data.path(field).isTextual()) throw new IllegalArgumentException("MQ1 string field required: "+field);
            if(data.hasNonNull("inventoryId") && !data.path("inventoryId").isTextual())
                throw new IllegalArgumentException("MQ1 inventory ID must be string");
            CreateOrderMessage message=json.treeToValue(data,CreateOrderMessage.class);
            if(!message.eventId().equals(root.path("eventId").asText()) ||
                !message.requestId().equals(root.path("traceId").asText()))
                throw new IllegalArgumentException("MQ1 identity conflict");
            return message;
        } catch (IllegalArgumentException e) { throw e; }
          catch (Exception e) { throw new IllegalArgumentException("invalid MQ1",e); }
    }
    private record Envelope(int schemaVersion,String eventId,String eventType,long occurredAt,String traceId,CreateOrderMessage data) {}
}
