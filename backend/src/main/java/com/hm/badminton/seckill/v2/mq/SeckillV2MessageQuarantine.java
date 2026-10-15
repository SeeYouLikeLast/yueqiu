package com.hm.badminton.seckill.v2.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.seckill.v2.support.SeckillV2IdAllocator;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2MessageQuarantine {
    private final JdbcTemplate jdbc; private final SeckillV2IdAllocator ids;
    private final ObjectMapper json=new ObjectMapper();
    public SeckillV2MessageQuarantine(JdbcTemplate jdbc,SeckillV2IdAllocator ids) {this.jdbc=jdbc;this.ids=ids;}
    public void persist(String payload,String error) {persist(payload,error,"CREATE");}
    public void persist(String payload,String error,String kind) {
        if(!java.util.Set.of("CREATE","TIMEOUT","PAYMENT","MAIL").contains(kind))throw new IllegalArgumentException("invalid recovery kind");
        try {
            byte[] digest=MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8));
            String hash=HexFormat.of().formatHex(digest);
            // 2、MQ3 合同只允许身份字段；损坏原文可能夹带邮箱/凭据，人工记录只保留摘要与长度。
            String body="MAIL".equals(kind)?json.writeValueAsString(Map.of("sha256",hash,"length",payload.length())):
                json.writeValueAsString(Map.of("raw",payload.length()>16000?payload.substring(0,16000):payload));
            LocalDateTime now=LocalDateTime.now(ZoneOffset.UTC);
            // 1、无论消息内容能否解析，都先写入人工隔离记录；数据库不可用时抛出让 Broker 重投。
            jdbc.update("insert into seckill_recovery_task(id,task_key,kind,biz_id,payload,status,last_error_code,audit_note,created_at,updated_at) "+
                "values(?,?,?,?,?,'MANUAL',?,?,?,?) on duplicate key update task_key=task_key",
                ids.nextId(),kind.toLowerCase()+"-quarantine:"+hash,kind,hash,body,error,kind+" requires manual inspection",now,now);
        } catch(RuntimeException e) {throw e;}
          catch(Exception e) {throw new IllegalStateException("cannot quarantine MQ1",e);}
    }
}
