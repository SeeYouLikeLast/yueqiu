package com.hm.badminton.seckill.v2.service;

import com.hm.badminton.common.BusinessException;
import com.hm.badminton.config.SeckillV2Properties;
import com.hm.badminton.seckill.v2.mapper.*;
import com.hm.badminton.seckill.v2.model.*;
import com.hm.badminton.seckill.v2.mq.*;
import com.hm.badminton.seckill.v2.redis.SeckillV2RedisGateway;
import com.hm.badminton.seckill.v2.support.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2AdmissionService {
    private final SeckillActivityV2Mapper activities; private final SeckillStockMapper stocks;
    private final SeckillRequestMapper requests; private final SeckillV2RedisGateway redis;
    private final SeckillV2CreatePublisher publisher; private final SeckillV2IdAllocator ids;
    private final SeckillV2QueryService query; private final SeckillV2Clock clock; private final SeckillV2Properties config;
    public SeckillV2AdmissionService(SeckillActivityV2Mapper a,SeckillStockMapper s,SeckillRequestMapper r,
        SeckillV2RedisGateway g,SeckillV2CreatePublisher p,SeckillV2IdAllocator i,
        SeckillV2QueryService q,SeckillV2Clock c,SeckillV2Properties cfg) {
        activities=a; stocks=s; requests=r; redis=g; publisher=p; ids=i; query=q; clock=c; config=cfg;
    }
    public SeckillV2QueryService.RequestVO submit(long user,int type,long activity,String requestId) {
        if(user<=0 || activity<=0 || (type!=1 && type!=2) || !validUuid(requestId))
            throw new BusinessException(422,"请求参数错误");
        RequestRow persisted=requests.select(requestId);
        if(persisted!=null) {
            if(persisted.getUserId()!=user || persisted.getType()!=type || persisted.getActivityId()!=activity)
                throw new BusinessException(409,"请求标识已被使用");
            return query.request(user,type,activity,requestId);
        }
        ActivityRow a=activities.select(type,activity); StockRow stock=stocks.select(type,activity);
        if(a==null || stock==null || a.getStatus()!=1 || stock.getStatus()!=V2States.ActivityState.OPEN ||
            !Objects.equals(a.getProductId(),stock.getProductId()) ||
            !Objects.equals(a.getInventoryId(),stock.getInventoryId()))
            throw new BusinessException(404,"活动不存在");
        long now=clock.now().toEpochMilli();
        if(now<SeckillV2OrderService.epoch(a.getStartAt()) || now>=SeckillV2OrderService.epoch(a.getEndAt()))
            throw new BusinessException(409,"活动不在开放时间");
        var gate=redis.gate(type,activity);
        if(gate==null || !"OPEN".equals(gate.state()) || gate.epoch()!=stock.getCacheEpoch() ||
            !Long.toString(a.getProductId()).equals(gate.productId()) ||
            !Objects.equals(a.getInventoryId()==null?"":a.getInventoryId().toString(),gate.inventoryId()) ||
            !a.getSeckillPrice().toPlainString().equals(gate.price()))
            throw new BusinessException(503,"准入暂不可用");
        // 1、候选编号在业务事务外领取；续领号段不会占住建单事务的连接。
        long candidate=ids.nextId(); String hash=hash(user,type,activity,requestId);
        var command=new CreateOrderMessage(requestId,Long.toString(candidate),Long.toString(user),type,
            Long.toString(activity),a.getProductId().toString(),a.getInventoryId()==null?null:a.getInventoryId().toString(),
            1,a.getSeckillPrice().toPlainString(),"CNY",now,now+config.getAdmissionTimeoutSeconds()*1000L,
            gate.epoch(),hash);
        SeckillV2RedisGateway.Result result;
        try {result=redis.reserve(command);} catch(Exception e){throw new BusinessException(503,"准入结果待核实，请使用原请求标识重试");}
        if("EXISTING_OWNER".equals(result.code())) throw new BusinessException(409,"已有进行中的请求");
        if("PAYLOAD_CONFLICT".equals(result.code())) throw new BusinessException(409,"请求标识冲突");
        if(!"ACCEPTED".equals(result.code()) && !"EXISTING_REQUEST".equals(result.code()))
            throw new BusinessException("SOLD_OUT".equals(result.code())?409:503,"活动暂不可购买");
        // 2、重复提交只读取原凭证，不能用新候选编号发送消息或返回其他用户的订单。
        var receipt=redis.read(type,activity,gate.epoch(),requestId);
        if(receipt==null || !receipt.message().userId().equals(Long.toString(user)) ||
            !receipt.message().payloadHash().equals(hash)) throw new BusinessException(409,"请求标识冲突");
        if("ACCEPTED".equals(result.code())) dispatch(receipt.message());
        return query.receipt(receipt.message(),"PUBLISHED".equals(redis.read(type,activity,gate.epoch(),requestId).state())?
            "QUEUING":"CONFIRMING");
    }
    public void dispatch(CreateOrderMessage message) {
        dispatchAt(message,clock.now().toEpochMilli());
    }
    void dispatchAt(CreateOrderMessage message,long now) {
        String token=UUID.randomUUID().toString();
        if(!redis.claim(message,token,now,now+config.getPublishLeaseSeconds()*1000L)) return;
        SeckillV2CreatePublisher.State state=publisher.send(message);
        redis.published(message,token,now,state==SeckillV2CreatePublisher.State.ACK);
    }
    private static boolean validUuid(String id) {
        try {return id!=null && UUID.fromString(id).toString().equals(id);}catch(Exception e){return false;}
    }
    private static String hash(long user,int type,long activity,String id) {
        try {
            byte[] digest=MessageDigest.getInstance("SHA-256").digest((user+":"+type+":"+activity+":"+id).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        }catch(Exception e){throw new IllegalStateException(e);}
    }
}
