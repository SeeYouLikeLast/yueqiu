package com.hm.badminton.seckill.v2;

import com.hm.badminton.seckill.v2.redis.SeckillV2RedisGateway;
import com.hm.badminton.seckill.v2.mq.CreateOrderMessage;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import static org.assertj.core.api.Assertions.*;

@EnabledIfSystemProperty(named="seckillV2.redis",matches="true")
class SeckillV2RedisTest {
    LettuceConnectionFactory factory; StringRedisTemplate redis; SeckillV2RedisGateway gateway;
    long activity; String prefix;
    @BeforeEach void setup() {
        factory=new LettuceConnectionFactory("127.0.0.1",26379); factory.afterPropertiesSet(); factory.start();
        redis=new StringRedisTemplate(factory); gateway=new SeckillV2RedisGateway(redis,new com.fasterxml.jackson.databind.ObjectMapper());
        activity=System.nanoTime(); prefix="sk:v2:{2:"+activity+"}";
        gateway.prepare(2,activity,1,1,5,null,"99.00",1000,10000);
    }
    @AfterEach void cleanup() { redis.delete(redis.keys(prefix+"*")); factory.destroy(); }
    CreateOrderMessage message(String request,long user,long epoch) {
        return new CreateOrderMessage(request,"4000000000000000001",Long.toString(user),2,Long.toString(activity),"5",null,1,"99.00","CNY",2000,32000,epoch,"a".repeat(64));
    }
    @Test void duplicateRequestAndOwnerWinBeforeSoldOutAndReleaseIsFenced() {
        String id=java.util.UUID.randomUUID().toString(); var m=message(id,7,1);
        assertThat(gateway.reserve(m).code()).isEqualTo("ACCEPTED");
        assertThat(gateway.reserve(m).code()).isEqualTo("EXISTING_REQUEST");
        assertThat(gateway.reserve(message(java.util.UUID.randomUUID().toString(),7,1)).requestId()).isEqualTo(id);
        assertThat(gateway.reserve(message(java.util.UUID.randomUUID().toString(),8,1)).code()).isEqualTo("SOLD_OUT");
        assertThat(gateway.release(message(id,8,1),4000)).isEqualTo("OWNER_MISMATCH");
        assertThat(gateway.release(message(id,7,2),4000)).isEqualTo("EPOCH_MISMATCH");
        assertThat(gateway.release(m,4000)).isEqualTo("APPLIED");
        assertThat(gateway.release(m,4001)).isEqualTo("ALREADY");
        assertThat(redis.opsForValue().get(prefix+":e:1:stock")).isEqualTo("1");
    }
    @Test void venueStillRejectsMissingNullOrMismatchedInventoryBeforeStockMutation() throws Exception {
        String venue="sk:v2:{1:"+activity+"}",e=venue+":e:1";
        try {
            gateway.prepare(1,activity,1,1,5,88L,"99.00",1000,10000);
            var valid=new CreateOrderMessage(java.util.UUID.randomUUID().toString(),"4000000000000000001","7",1,Long.toString(activity),"5","88",1,"99.00","CNY",2000,32000,1,"a".repeat(64));
            var json=new com.fasterxml.jackson.databind.ObjectMapper();
            var script=new org.springframework.data.redis.core.script.DefaultRedisScript<String>();
            script.setLocation(new org.springframework.core.io.ClassPathResource("lua/seckill_v2_reserve.lua"));script.setResultType(String.class);
            for(String inventory:new String[]{null,"null","\"89\""}){
                var raw=(com.fasterxml.jackson.databind.node.ObjectNode)json.valueToTree(valid);
                if(inventory==null)raw.remove("inventoryId");else raw.set("inventoryId",json.readTree(inventory));
                String result=redis.execute(script,java.util.List.of(venue+":gate",e+":stock",e+":owners",e+":req:"+valid.requestId(),e+":dispatch",e+":pending",venue+":request-epochs"),json.writeValueAsString(raw));
                assertThat(json.readTree(result).path("code").asText()).isEqualTo("PAYLOAD_CONFLICT");
                assertThat(redis.opsForValue().get(e+":stock")).isEqualTo("1");
                assertThat(redis.opsForHash().size(e+":owners")).isZero();
            }
            assertThat(gateway.reserve(valid).code()).isEqualTo("ACCEPTED");
        }finally{redis.delete(redis.keys(venue+"*"));}
    }
    @Test void wrongKeyTypesFailBeforeAnyMutationAndPrepareNeverOverwritesActiveStock() {
        redis.delete(prefix+":e:1:dispatch"); redis.opsForValue().set(prefix+":e:1:dispatch","bad");
        assertThatThrownBy(()->gateway.reserve(message(java.util.UUID.randomUUID().toString(),7,1))).isInstanceOf(RuntimeException.class);
        assertThat(redis.opsForValue().get(prefix+":e:1:stock")).isEqualTo("1");
        assertThatThrownBy(()->gateway.prepare(2,activity,1,10,5,null,"99.00",1000,10000)).isInstanceOf(RuntimeException.class);
        assertThat(redis.opsForValue().get(prefix+":e:1:stock")).isEqualTo("1");
    }
    @Test void claimAndPublishAreLeasedPendingSurvivesAckAndConfirmCannotRelease() {
        var m=message(java.util.UUID.randomUUID().toString(),7,1); gateway.reserve(m);
        assertThat(gateway.claim(m,"lease-a",2001,5000)).isTrue();
        assertThat(gateway.claim(m,"lease-b",2002,5001)).isFalse();
        gateway.published(m,"lease-b",2003,true); assertThat(gateway.read(2,activity,1,m.requestId()).state()).isEqualTo("RESERVED");
        gateway.published(m,"lease-a",2003,true); assertThat(gateway.read(2,activity,1,m.requestId()).state()).isEqualTo("PUBLISHED");
        assertThat(redis.opsForZSet().size(prefix+":e:1:pending")).isEqualTo(1);
        assertThat(gateway.confirm(m,4000)).isEqualTo("APPLIED");
        assertThat(gateway.release(m,4001)).isEqualTo("TERMINAL");
        assertThat(redis.opsForValue().get(prefix+":e:1:stock")).isEqualTo("0");
    }
    @Test void requestEpochIndexRecoversOldReceiptAndIsTypeCheckedBeforeReservation() {
        var m=message(java.util.UUID.randomUUID().toString(),7,1);
        assertThat(gateway.reserve(m).code()).isEqualTo("ACCEPTED");
        assertThat(redis.opsForHash().get(prefix+":request-epochs",m.requestId())).isEqualTo("1");
        redis.opsForHash().put(prefix+":gate","epoch","2");
        assertThat(gateway.readExisting(2,activity,m.requestId()).message()).isEqualTo(m);
        redis.delete(prefix+":request-epochs");
        redis.opsForValue().set(prefix+":request-epochs","wrong-type");
        assertThatThrownBy(()->gateway.reserve(message(java.util.UUID.randomUUID().toString(),8,2)))
            .isInstanceOf(RuntimeException.class);
        assertThat(redis.opsForValue().get(prefix+":e:1:stock")).isEqualTo("0");
    }
    @Test void manualQuarantineFencesOldPublisherAndRepeatedCleanupRemovesStaleIndexes() {
        var m=message(java.util.UUID.randomUUID().toString(),7,1);
        assertThat(gateway.reserve(m).code()).isEqualTo("ACCEPTED");
        assertThat(gateway.claim(m,"old-lease",2001,6000)).isTrue();
        assertThat(gateway.quarantine(m)).isEqualTo("APPLIED");
        assertThat(gateway.published(m,"old-lease",2002,false)).isEqualTo("STALE");
        assertThat(gateway.claim(m,"new-lease",3000,7000)).isFalse();
        redis.opsForZSet().add(prefix+":e:1:dispatch",m.requestId(),3001);
        redis.opsForZSet().add(prefix+":e:1:pending",m.requestId(),3001);
        assertThat(gateway.quarantine(m)).isEqualTo("ALREADY");
        assertThat(redis.opsForZSet().score(prefix+":e:1:dispatch",m.requestId())).isNull();
        assertThat(redis.opsForZSet().score(prefix+":e:1:pending",m.requestId())).isNull();
        assertThat(gateway.read(2,activity,1,m.requestId())).isNotNull();
        assertThat(redis.opsForHash().get(prefix+":e:1:owners","7")).isEqualTo(m.requestId()+":HELD");
        assertThat(redis.opsForValue().get(prefix+":e:1:stock")).isEqualTo("0");
    }
}
