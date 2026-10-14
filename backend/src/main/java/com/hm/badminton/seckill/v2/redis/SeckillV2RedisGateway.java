package com.hm.badminton.seckill.v2.redis;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.seckill.v2.mq.CreateOrderMessage;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import java.util.*;
@Component
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2RedisGateway {
    private final StringRedisTemplate redis; private final ObjectMapper json;
    public record Result(String code,String requestId,String orderId,String state) {}
    public record Receipt(CreateOrderMessage message,String state) {}
    public SeckillV2RedisGateway(StringRedisTemplate redis,ObjectMapper json) { this.redis=redis; this.json=json; }
    public static String prefix(int type,long activity) { return "sk:v2:{"+type+":"+activity+"}"; }
    public record Gate(String state,long epoch,String productId,String inventoryId,String price,long startAt,long endAt) {}
    public Gate gate(int type,long activity) {
        Map<Object,Object> fields=redis.opsForHash().entries(prefix(type,activity)+":gate");
        if(fields.isEmpty()) return null;
        try {return new Gate((String)fields.get("state"),Long.parseLong((String)fields.get("epoch")),
            (String)fields.get("productId"),(String)fields.get("inventoryId"),(String)fields.get("price"),
            Long.parseLong((String)fields.get("startAt")),Long.parseLong((String)fields.get("endAt")));}
        catch(Exception e){throw new IllegalStateException("invalid v2 gate",e);}
    }
    private List<String> keys(CreateOrderMessage m) {
        String p=prefix(m.type(),Long.parseLong(m.activityId())), e=p+":e:"+m.epoch();
        return List.of(p+":gate",e+":stock",e+":owners",e+":req:"+m.requestId(),e+":dispatch",e+":pending",p+":request-epochs");
    }
    private String run(String name,List<String> keys,String... args) {
        var script=new DefaultRedisScript<String>(); script.setLocation(new ClassPathResource("lua/seckill_v2_"+name+".lua")); script.setResultType(String.class);
        return redis.execute(script,keys,(Object[])args);
    }
    private String encode(Object value) { try{return json.writeValueAsString(value);}catch(Exception e){throw new IllegalArgumentException(e);} }
    public Result reserve(CreateOrderMessage m) {
        try { return json.readValue(run("reserve",keys(m),encode(m)),Result.class); }
        catch(Exception e) {throw new IllegalStateException("admission result unknown",e);}
    }
    public void prepare(int type,long activity,long epoch,int stock,long product,Long inventory,String price,long start,long end) {
        String p=prefix(type,activity),e=p+":e:"+epoch;
        run("prepare",List.of(p+":gate",e+":stock",e+":owners",e+":dispatch",e+":pending",p+":request-epochs"),
            Long.toString(epoch),Integer.toString(stock),Long.toString(product),inventory==null?"":inventory.toString(),price,Long.toString(start),Long.toString(end));
    }
    public Receipt read(int type,long activity,long epoch,String request) {
        Map<Object,Object> data=redis.opsForHash().entries(prefix(type,activity)+":e:"+epoch+":req:"+request);
        if(data.isEmpty()) return null;
        try {return new Receipt(json.readValue((String)data.get("message"),CreateOrderMessage.class),(String)data.get("state"));}
        catch(Exception e){throw new IllegalStateException("corrupt Redis receipt",e);}
    }
    public Receipt readExisting(int type,long activity,String request) {
        String p=prefix(type,activity);
        Object remembered=redis.opsForHash().get(p+":request-epochs",request);
        if(remembered!=null) {
            long epoch=Long.parseLong((String)remembered);
            Receipt receipt=read(type,activity,epoch,request);
            if(receipt==null) throw new IllegalStateException("indexed v2 receipt missing");
            return receipt;
        }
        Gate current=gate(type,activity);
        return current==null?null:read(type,activity,current.epoch(),request);
    }
    public boolean claim(CreateOrderMessage m,String token,long now,long until) {return "CLAIMED".equals(run("claim",keys(m),m.requestId(),Long.toString(m.epoch()),m.userId(),token,Long.toString(now),Long.toString(until)));}
    public String published(CreateOrderMessage m,String token,long now,boolean ack) { return run("publish",keys(m),m.requestId(),Long.toString(m.epoch()),m.userId(),token,Long.toString(now),ack?"ACK":"UNKNOWN"); }
    public String release(CreateOrderMessage m,long now) {return run("release",keys(m),m.requestId(),Long.toString(m.epoch()),m.userId(),Long.toString(now));}
    public String confirm(CreateOrderMessage m,long now) {return run("confirm",keys(m),m.requestId(),Long.toString(m.epoch()),m.userId(),Long.toString(now));}
    public String quarantine(CreateOrderMessage m) {return run("quarantine",keys(m),m.requestId(),Long.toString(m.epoch()),m.userId());}
    public Set<String> due(int type,long activity,long epoch,String index,long now,int limit) {
        return redis.opsForZSet().rangeByScore(prefix(type,activity)+":e:"+epoch+":"+index,0,now,0,limit);
    }
    public void orderVisible(CreateOrderMessage m) { run("visible",keys(m),m.requestId(),Long.toString(m.epoch()),m.userId()); }
}
