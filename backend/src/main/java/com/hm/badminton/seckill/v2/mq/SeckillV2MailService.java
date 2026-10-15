package com.hm.badminton.seckill.v2.mq;

import com.hm.badminton.config.SeckillV2Properties;
import com.hm.badminton.seckill.v2.support.SeckillV2Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2MailService {
    private static final Logger log=LoggerFactory.getLogger(SeckillV2MailService.class);
    private record Task(long id,String eventId,String eventType,long orderId,String recipient,String subject,
        String templateData,String publishState,int publishAttempts,String deliveryState,int sendAttempts,
        LocalDateTime sendLeaseUntil) {}
    public static final class InvalidIdentity extends RuntimeException {}
    private final JdbcTemplate jdbc;private final SeckillV2Clock clock;private final SeckillV2Properties settings;
    private final SeckillV2MailPublisher publisher;private final SeckillV2MailGateway gateway;
    public SeckillV2MailService(JdbcTemplate jdbc,SeckillV2Clock clock,SeckillV2Properties settings,
        SeckillV2MailPublisher publisher,SeckillV2MailGateway gateway){
        this.jdbc=jdbc;this.clock=clock;this.settings=settings;this.publisher=publisher;this.gateway=gateway;
    }
    private List<Task> read(long id){
        return jdbc.query("select id,event_id,event_type,order_id,recipient,subject,template_data,publish_state,publish_attempts,delivery_state,send_attempts,send_lease_until "+
            "from seckill_mail_task where id=?",(rs,n)->new Task(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getLong(4),
                rs.getString(5),rs.getString(6),rs.getString(7),rs.getString(8),rs.getInt(9),rs.getString(10),rs.getInt(11),
                rs.getObject(12,LocalDateTime.class)),id);
    }
    private LocalDateTime retryAt(int attempt){
        long seconds=Math.min(settings.getRetryMaxSeconds(),1L<<Math.min(20,Math.max(0,attempt-1)));
        return clock.utcNow().plusSeconds(seconds).plusNanos(ThreadLocalRandom.current().nextLong(1_000_001)*1_000);
    }
    @Scheduled(fixedDelayString="${hm.seckill-v2.dispatch-scan-millis:1000}")
    public void dispatchScheduled(){dispatchDue(settings.getBatchSize());}
    public void dispatchDue(int limit){
        LocalDateTime now=clock.utcNow();
        List<Long> ids=jdbc.query("select id from seckill_mail_task where delivery_state in ('WAITING','RETRY') "+
            "and (next_send_at is null or next_send_at<=?) and (publish_lease_until is null or publish_lease_until<=?) "+
            "and ((publish_state in ('PENDING','INFLIGHT') and (next_publish_at is null or next_publish_at<=?)) "+
            "or (publish_state='PUBLISHED' and last_published_at<=?)) order by id limit ?",
            (rs,n)->rs.getLong(1),now,now,now,now.minusSeconds(settings.getMailRedriveAfterSeconds()),limit);
        for(long id:ids)dispatchOne(id);
    }
    private void dispatchOne(long id){
        LocalDateTime now=clock.utcNow();String token=UUID.randomUUID().toString();
        // 1、发布租约和投递状态分别维护；SKIPPED 等终态即使 publish_state=PENDING 也不得发 MQ3。
        if(jdbc.update("update seckill_mail_task set publish_state='INFLIGHT',publish_attempts=publish_attempts+1,"+
            "publish_lease_token=?,publish_lease_until=?,updated_at=?,version=version+1 where id=? "+
            "and delivery_state in ('WAITING','RETRY') and (next_send_at is null or next_send_at<=?) "+
            "and (publish_lease_until is null or publish_lease_until<=?) "+
            "and ((publish_state in ('PENDING','INFLIGHT') and (next_publish_at is null or next_publish_at<=?)) "+
            "or (publish_state='PUBLISHED' and last_published_at<=?))",
            token,now.plusSeconds(settings.getPublishLeaseSeconds()),now,id,now,now,now,now.minusSeconds(settings.getMailRedriveAfterSeconds()))!=1)return;
        Task task=read(id).getFirst();
        SeckillV2MailPublisher.State result;
        try {result=publisher.send(new PaidMailMessage(Long.toString(id),Long.toString(task.orderId()),clock.now().toEpochMilli()));}
        catch(RuntimeException e){result=SeckillV2MailPublisher.State.UNKNOWN;}
        now=clock.utcNow();
        if(result==SeckillV2MailPublisher.State.ACK){
            // 2、Broker ACK 只落发布字段；消费者可能已经先完成 SENT。
            jdbc.update("update seckill_mail_task set publish_state='PUBLISHED',last_published_at=?,next_publish_at=null,"+
                "publish_lease_token=null,publish_lease_until=null,"+
                "last_error_code=case when last_error_code='BROKER_UNKNOWN' then null else last_error_code end,"+
                "updated_at=?,version=version+1 "+
                "where id=? and publish_state='INFLIGHT' and publish_lease_token=?",now,now,id,token);
        }else{
            jdbc.update("update seckill_mail_task set publish_state='PENDING',next_publish_at=?,publish_lease_token=null,"+
                "publish_lease_until=null,last_error_code=case when delivery_state in ('WAITING','RETRY') "+
                "then coalesce(last_error_code,'BROKER_UNKNOWN') else last_error_code end,updated_at=?,version=version+1 "+
                "where id=? and publish_state='INFLIGHT' and publish_lease_token=?",retryAt(task.publishAttempts()),now,id,token);
            log.warn("v2 mail publish outcome unknown taskId={} eventId={}",id,task.eventId());
        }
    }
    public void deliver(PaidMailMessage message){
        List<Task> rows=read(message.numericTaskId());
        if(rows.isEmpty())throw new InvalidIdentity();
        Task task=rows.getFirst();
        if(!"PAID_MAIL".equals(task.eventType())||task.orderId()!=message.numericOrderId()||!task.eventId().equals(message.eventId()))
            throw new InvalidIdentity();
        if(List.of("SENT","SKIPPED","FAILED","UNKNOWN").contains(task.deliveryState()))return;
        LocalDateTime now=clock.utcNow();
        if("SENDING".equals(task.deliveryState())){
            if(task.sendLeaseUntil()!=null && !task.sendLeaseUntil().isAfter(now))markExpiredUnknown(task.id(),now);
            return;
        }
        if(task.sendAttempts()>=settings.getMailMaxSendAttempts()){
            jdbc.update("update seckill_mail_task set delivery_state='FAILED',next_send_at=null,last_error_code='SMTP_RETRY_EXHAUSTED',"+
                "updated_at=?,version=version+1 where id=? and delivery_state in ('WAITING','RETRY') and send_attempts>=?",
                now,task.id(),settings.getMailMaxSendAttempts());
            return;
        }
        if(!gateway.configured()){
            // 3、SMTP 缺配置时保留业务积压；付款和 Broker 消费都不触发同步发信兜底。
            jdbc.update("update seckill_mail_task set next_send_at=?,last_error_code='SMTP_UNCONFIGURED',updated_at=? "+
                "where id=? and delivery_state in ('WAITING','RETRY')",now.plusSeconds(settings.getRetryMaxSeconds()),now,task.id());
            log.warn("v2 SMTP unconfigured taskId={} eventId={}",task.id(),task.eventId());return;
        }
        String token=UUID.randomUUID().toString();
        if(jdbc.update("update seckill_mail_task set delivery_state='SENDING',send_attempts=send_attempts+1,"+
            "send_lease_token=?,send_lease_until=?,next_send_at=null,updated_at=?,version=version+1 where id=? "+
            "and delivery_state in ('WAITING','RETRY') and send_attempts<? and (next_send_at is null or next_send_at<=?)",
            token,now.plusSeconds(settings.getMailSendLeaseSeconds()),now,task.id(),settings.getMailMaxSendAttempts(),now)!=1)return;
        int attempt=task.sendAttempts()+1;
        try {
            String providerId=gateway.send(new SeckillV2MailGateway.Mail(task.id(),task.eventId(),task.recipient(),task.subject(),task.templateData()));
            now=clock.utcNow();
            // 4、SMTP 已接受后只允许本租约写 SENT；写库异常向 Broker 抛出，后续按 SENDING/UNKNOWN 人工核查。
            if(jdbc.update("update seckill_mail_task set delivery_state='SENT',sent_at=?,provider_message_id=?,"+
                "send_lease_token=null,send_lease_until=null,last_error_code=null,updated_at=?,version=version+1 "+
                "where id=? and delivery_state='SENDING' and send_lease_token=?",now,providerId,now,task.id(),token)!=1)
                log.warn("v2 mail acceptance had stale lease taskId={} eventId={}",task.id(),task.eventId());
        }catch(SeckillV2MailGateway.Transient e){
            now=clock.utcNow();boolean exhausted=attempt>=settings.getMailMaxSendAttempts();
            jdbc.update("update seckill_mail_task set delivery_state=?,next_send_at=?,send_lease_token=null,send_lease_until=null,"+
                "last_error_code=?,updated_at=?,version=version+1 where id=? and delivery_state='SENDING' and send_lease_token=?",
                exhausted?"FAILED":"RETRY",exhausted?null:retryAt(attempt),exhausted?"SMTP_RETRY_EXHAUSTED":e.code(),now,task.id(),token);
            if(exhausted)log.warn("v2 mail retry exhausted taskId={} eventId={}",task.id(),task.eventId());
        }catch(SeckillV2MailGateway.Permanent e){
            now=clock.utcNow();
            jdbc.update("update seckill_mail_task set delivery_state='FAILED',send_lease_token=null,send_lease_until=null,"+
                "last_error_code=?,updated_at=?,version=version+1 where id=? and delivery_state='SENDING' and send_lease_token=?",
                e.code(),now,task.id(),token);
            log.warn("v2 mail permanently rejected taskId={} eventId={}",task.id(),task.eventId());
        }catch(SeckillV2MailGateway.Ambiguous e){
            now=clock.utcNow();
            jdbc.update("update seckill_mail_task set delivery_state='UNKNOWN',send_lease_token=null,send_lease_until=null,"+
                "last_error_code=?,updated_at=?,version=version+1 where id=? and delivery_state='SENDING' and send_lease_token=?",
                e.code(),now,task.id(),token);
            log.warn("v2 mail acceptance unknown taskId={} eventId={}",task.id(),task.eventId());
        }
    }
    @Scheduled(fixedDelayString="${hm.seckill-v2.recovery-scan-millis:5000}")
    public void recoverScheduled(){recoverDue(settings.getBatchSize());}
    public void recoverDue(int limit){
        LocalDateTime now=clock.utcNow();
        List<Long> ids=jdbc.query("select id from seckill_mail_task where delivery_state='SENDING' and send_lease_until<=? order by send_lease_until,id limit ?",
            (rs,n)->rs.getLong(1),now,limit);
        for(long id:ids)markExpiredUnknown(id,clock.utcNow());
    }
    private void markExpiredUnknown(long id,LocalDateTime now){
        // 5、失联的 SENDING 可能已经被 SMTP 接受；租约过期一律隔离为 UNKNOWN，不盲目再发。
        if(jdbc.update("update seckill_mail_task set delivery_state='UNKNOWN',send_lease_token=null,send_lease_until=null,"+
            "last_error_code='SEND_LEASE_EXPIRED',updated_at=?,version=version+1 where id=? and delivery_state='SENDING' and send_lease_until<=?",
            now,id,now)==1)log.warn("v2 mail sending lease expired taskId={}",id);
    }
}
