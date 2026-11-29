package com.hm.badminton.seckill.v2.service;

import com.hm.badminton.config.SeckillV2Properties;
import com.hm.badminton.seckill.v2.mapper.*;
import com.hm.badminton.seckill.v2.model.*;
import com.hm.badminton.seckill.v2.model.V2States.*;
import com.hm.badminton.seckill.v2.mq.*;
import com.hm.badminton.seckill.v2.redis.SeckillV2RedisGateway;
import com.hm.badminton.seckill.v2.support.SeckillV2Clock;
import com.hm.badminton.seckill.v2.events.SeckillEventHub;
import java.time.*;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2RecoveryService {
    @Autowired private PlatformTransactionManager transactions;
    @Autowired(required=false) private SeckillEventHub events;
    private final SeckillV2RedisGateway redis; private final SeckillV2AdmissionService admission;
    @org.springframework.beans.factory.annotation.Autowired
    private com.hm.badminton.config.SeckillV2Properties properties=new com.hm.badminton.config.SeckillV2Properties();
    private final SeckillV2OrderService orders; private final SeckillStockMapper stocks;
    private final SeckillRequestMapper requests; private final SeckillV2MessageQuarantine quarantine;
    private final SeckillV2Clock clock; private int cursorType; private long cursorActivity;
    public SeckillV2RecoveryService(SeckillV2RedisGateway g,SeckillV2AdmissionService a,SeckillV2OrderService o,
        SeckillStockMapper s,SeckillRequestMapper r,SeckillV2MessageQuarantine q,SeckillV2Clock c) {
        redis=g;admission=a;orders=o;stocks=s;requests=r;quarantine=q;clock=c;
    }
    @Scheduled(fixedDelayString="${hm.seckill-v2.dispatch-scan-millis:1000}")
    public synchronized void retryAdmission() {
        int limit=properties.getBatchSize();
        List<StockRow> batch=stocks.listScanAfter(cursorType,cursorActivity,limit);
        if(batch.isEmpty()) {cursorType=0;cursorActivity=0;return;}
        for(StockRow stock:batch) {
            cursorType=stock.getType(); cursorActivity=stock.getActivityId();
            var gate=redis.gate(stock.getType(),stock.getActivityId());
            if(gate==null || gate.epoch()!=stock.getCacheEpoch()) continue;
            retryPartition(stock.getType(),stock.getActivityId(),gate.epoch(),limit);
        }
    }
    public void retryPartition(int type,long activity,long epoch,int limit) {
        long now=clock.now().toEpochMilli();
        // 1、发送结果未知时只重投同一凭证和 eventId；不归还 Redis 入口名额。
        for(String id:redis.due(type,activity,epoch,"dispatch",now,limit)) {
            var receipt=redis.read(type,activity,epoch,id);
            if(receipt==null) throw new IllegalStateException("dispatch receipt missing");
            RequestRow decision=requests.select(id);
            if(decision!=null) {settle(decision,receipt.message());continue;}
            if(now>=receipt.message().admissionExpireAt()) abort(receipt.message());
            else admission.dispatchAt(receipt.message(),now);
        }
        // 2、Broker ACK 后索引仍在；截止后先通过 MySQL 请求墓碑与晚到建单串行化。
        for(String id:redis.due(type,activity,epoch,"pending",now,limit)) {
            var receipt=redis.read(type,activity,epoch,id);
            if(receipt==null) throw new IllegalStateException("pending receipt missing");
            RequestRow decision=requests.select(id);
            if(decision!=null) settle(decision,receipt.message());
            else abort(receipt.message());
        }
    }
    private void abort(CreateOrderMessage message) {
        try {orders.abortRequest(message,"QUEUE_TIMEOUT");}
        catch(SeckillV2OrderService.IdentityConflict e) {
            quarantineConflict(message); return;
        }
        RequestRow decision=requests.select(message.requestId());
        if(decision==null) throw new IllegalStateException("abort decision missing");
        settle(decision,message);
    }
    private void settle(RequestRow decision,CreateOrderMessage message) {
        // 3、跨活动相同 UUID 不能读取他人订单，不能用不匹配的 Redis 凭证补偿。
        if(!Objects.equals(decision.getUserId(),Long.valueOf(message.userId())) ||
            !Objects.equals(decision.getActivityId(),Long.valueOf(message.activityId())) ||
            !Objects.equals(decision.getType(),message.type()) || !Objects.equals(decision.getRedisEpoch(),message.epoch()) ||
            !Objects.equals(decision.getPayloadHash(),message.payloadHash())) {
            quarantineConflict(message); return;
        }
        if(decision.getStatus()==RequestState.ORDER_CREATED) redis.orderVisible(message);
        else if(decision.getStatus()==RequestState.CLOSED || decision.getStatus()==RequestState.FAILED) {
            String result=redis.release(message,clock.now().toEpochMilli());
            if("APPLIED".equals(result) || "ALREADY".equals(result)) return;
            throw new IllegalStateException("Redis release deferred");
        }
    }
    private void quarantineConflict(CreateOrderMessage message) {
        // 4、先落人工任务，再原子移除自动扫描索引；失败保留索引以便下轮重试，不释放异主凭证。
        quarantine.persist(new SeckillV2MessageCodec(new com.fasterxml.jackson.databind.ObjectMapper()).encode(message),
            "REQUEST_IDENTITY_CONFLICT");
        String result=redis.quarantine(message);
        if(!"APPLIED".equals(result) && !"ALREADY".equals(result))
            throw new IllegalStateException("Redis quarantine deferred: "+result);
    }
    @Scheduled(fixedDelayString="${hm.seckill-v2.recovery-scan-millis:5000}")
    public void syncRedis() {
        LocalDateTime now=clock.utcNow();
        for(RequestRow row:requests.listRedisSyncDue(now,properties.getBatchSize())) {
            String token=UUID.randomUUID().toString();
            if(requests.claimRedisSync(row.getRequestId(),token,now.plusSeconds(30),now)!=1) continue;
            try {
                var receipt=redis.read(row.getType(),row.getActivityId(),row.getRedisEpoch(),row.getRequestId());
                if(receipt==null || !Objects.equals(receipt.message().userId(),row.getUserId().toString()) ||
                    !Objects.equals(receipt.message().payloadHash(),row.getPayloadHash()))
                    throw new IllegalStateException("receipt missing or identity mismatch");
                String result=row.getRedisAction()==RedisAction.RELEASE?
                    redis.release(receipt.message(),clock.now().toEpochMilli()):
                    redis.confirm(receipt.message(),clock.now().toEpochMilli());
                if(!"APPLIED".equals(result) && !"ALREADY".equals(result)) throw new IllegalStateException("redis sync "+result);
                // 5、Redis 成功后，用短事务记录 DONE；Redis 调用不占用数据库事务。
                // 租约/epoch CAS 失败或事务回滚时不能通知。崩溃重试时 Lua 的 ALREADY 同样可完成提交。
                new TransactionTemplate(transactions).executeWithoutResult(status -> {
                    if(requests.completeRedisSync(row.getRequestId(),row.getRedisEpoch(),token,clock.utcNow())!=1)
                        throw new IllegalStateException("sync CAS failed");
                    // 6、提交后推送状态变化提示，前端重查即可读到 releasePending=false。
                    // 关闭订单的通知早于 Redis 释放，不能替代此通知；断线仍由查询恢复兜底。
                    if(events!=null) events.changed(row.getUserId(),row.getRequestId(),
                        row.getOrderId()==null?null:row.getOrderId().toString());
                });
            } catch(Exception e) {
                int delay=Math.min(300,1<<Math.min(8,row.getRedisRetryCount()==null?0:row.getRedisRetryCount()));
                requests.deferRedisSync(row.getRequestId(),token,clock.utcNow().plusSeconds(delay),
                    e instanceof IllegalStateException?"SYNC_STATE":"REDIS_UNAVAILABLE",clock.utcNow());
            }
        }
    }
}
