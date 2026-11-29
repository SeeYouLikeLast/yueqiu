package com.hm.badminton.seckill.v2;

import com.hm.badminton.seckill.v2.redis.SeckillV2RedisGateway;
import com.hm.badminton.seckill.v2.service.SeckillV2InventoryService;
import java.time.*;
import java.util.*;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.*;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.mybatis.spring.annotation.MapperScan;

/** Full production component wiring with test configurations excluded from classpath scanning. */
final class SeckillV2LiveFixture implements AutoCloseable {
    static final String SECRET="disposable-loopback-hmac-only";
    final String schema="hm_seckill_v2_live_"+UUID.randomUUID().toString().replace("-","");
    final DriverManagerDataSource admin;
    final JdbcTemplate jdbc;
    final LoopbackSmtpServer smtp;
    ServletWebServerApplicationContext app;
    final Set<Long> activities=new LinkedHashSet<>();
    final List<String> tokenKeys=new ArrayList<>();
    record TimerObservation(String instance,String probeId,long dueAt,long receivedAt) {}
    final List<TimerObservation> timers=new java.util.concurrent.CopyOnWriteArrayList<>();
    record Consumption(String eventId,boolean success) {}
    final List<Consumption> consumed=new java.util.concurrent.CopyOnWriteArrayList<>();
    final SeckillV2MqDeliveryEvidence deliveryEvidence=new SeckillV2MqDeliveryEvidence();
    final Map<String,Long> timerSentNanos=new java.util.concurrent.ConcurrentHashMap<>();
    SeckillV2LiveFixture() throws Exception {this(jdbc->{});}
    SeckillV2LiveFixture(java.util.function.Consumer<JdbcTemplate> afterSchema) throws Exception {
        if(!Boolean.getBoolean("seckillV2.live"))throw new IllegalStateException("explicit -DseckillV2.live=true required");
        String password=System.getenv("SECKILL_V2_TEST_MYSQL_PASSWORD");
        if(password==null||password.isBlank())throw new IllegalStateException("disposable MySQL credential required");
        admin=new DriverManagerDataSource("jdbc:mysql://127.0.0.1:23307/hm_seckill_v2_test?serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true","root",password);
        guardSchema(schema);
        new JdbcTemplate(admin).execute("create database "+schema+" character set utf8mb4");
        try {
        String url="jdbc:mysql://127.0.0.1:23307/"+schema+"?serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true";
        var source=new DriverManagerDataSource(url,"root",password);jdbc=new JdbcTemplate(source);
        afterSchema.accept(jdbc);
        // 1、先验证实际连接的 schema/端口，再执行仅供新空库使用的旧 DDL 和显式增量迁移；绝不跑 data.sql。
        try(var connection=source.getConnection()){
            guardSchema(connection.getCatalog());
            if(!connection.getMetaData().getURL().startsWith("jdbc:mysql://127.0.0.1:23307/"))throw new IllegalStateException("non-test endpoint");
            ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/schema.sql"));
            ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/migration/V20261013__seckill_v2.sql"));
        }
        smtp=new LoopbackSmtpServer();
        } catch(Exception failure) {
            // 1、构造尚未返回也必须归还已取得的精确 schema；清理失败保留为 suppressed，不覆盖原异常。
            try {dropSchema();} catch(Exception cleanup) {failure.addSuppressed(cleanup);}
            throw failure;
        }
    }
    static void guardSchema(String value){if(value==null||!value.matches("hm_seckill_v2_live_[0-9a-f]{32}"))throw new IllegalArgumentException("not a disposable live schema");}
    ServletWebServerApplicationContext start(int port){
        String password=System.getenv("SECKILL_V2_TEST_MYSQL_PASSWORD");
        Map<String,Object> properties=new LinkedHashMap<>();
        properties.put("server.address","127.0.0.1");properties.put("server.port",port);
        properties.put("spring.datasource.url","jdbc:mysql://127.0.0.1:23307/"+schema+"?serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true");
        properties.put("spring.datasource.username","root");properties.put("spring.datasource.password",password);
        properties.put("spring.sql.init.mode","never");properties.put("spring.data.redis.host","127.0.0.1");properties.put("spring.data.redis.port",26379);
        properties.put("rocketmq.name-server","127.0.0.1:29876");
        properties.put("rocketmq.producer.group","hm-seckill-v2-live-"+UUID.randomUUID());
        properties.put("hm.seckill-v2.enabled",true);properties.put("hm.seckill-v2.mock-payment-secret",SECRET);
        // 2、首次空库扫描后由测试显式驱动生产扫描方法，排除后台时间竞争；MQ消费者始终真实运行。
        properties.put("hm.seckill-v2.dispatch-scan-millis",Boolean.getBoolean("seckillV2.browser")?1000:3600000);
        properties.put("hm.seckill-v2.recovery-scan-millis",Boolean.getBoolean("seckillV2.browser")?5000:3600000);
        properties.put("hm.seckill.mq-enabled",false);properties.put("hm.agent.enabled",false);
        properties.put("spring.ai.dashscope.enabled",false);properties.put("spring.ai.dashscope.api-key","disposable-no-network");
        properties.put("hm.minio.endpoint","http://127.0.0.1:1");
        properties.put("spring.mail.host","127.0.0.1");properties.put("spring.mail.port",smtp.port());
        properties.put("spring.mail.protocol","smtp");properties.put("spring.mail.username","sender@example.invalid");properties.put("spring.mail.password","disposable-only");
        properties.put("spring.mail.properties.mail.smtp.auth",false);properties.put("spring.mail.properties.mail.smtp.ssl.enable",false);
        properties.put("logging.level.org.apache.rocketmq","WARN");properties.put("logging.level.org.springframework","WARN");
        // Command arguments override application.yml and externally inherited environment defaults.
        String[] args=properties.entrySet().stream().map(e->"--"+e.getKey()+"="+e.getValue()).toArray(String[]::new);
        var started=(ServletWebServerApplicationContext)new SpringApplicationBuilder(LiveApplication.class).listeners(event->{
            if(event instanceof org.springframework.boot.context.event.ApplicationStartedEvent e){
                e.getApplicationContext().getBean(org.apache.rocketmq.spring.core.RocketMQTemplate.class).getProducer().getDefaultMQProducerImpl()
                    .registerSendMessageHook(new org.apache.rocketmq.client.hook.SendMessageHook(){
                        public String hookName(){return "live-timer-clock";}
                        public void sendMessageBefore(org.apache.rocketmq.client.hook.SendMessageContext context){
                            try{var message=new com.hm.badminton.seckill.v2.mq.TimerProbeMessage.Codec(new com.fasterxml.jackson.databind.ObjectMapper())
                                .decode(new String(context.getMessage().getBody(),java.nio.charset.StandardCharsets.UTF_8));
                                timerSentNanos.put(message.probeId(),System.nanoTime());
                                System.out.println("LIVE_TIMER_SEND probe="+message.probeId()+" due="+message.dueAt()+" instant="+Instant.now().toEpochMilli()+" millis="+System.currentTimeMillis());
                            }catch(IllegalArgumentException ignored){}
                        }
                        public void sendMessageAfter(org.apache.rocketmq.client.hook.SendMessageContext context){
                            var sent=context.getSendResult();
                            if(sent==null||sent.getSendStatus()!=org.apache.rocketmq.client.producer.SendStatus.SEND_OK)return;
                            try{String event=new com.fasterxml.jackson.databind.ObjectMapper().readTree(context.getMessage().getBody()).path("eventId").asText();
                                deliveryEvidence.publication(event,sent.getMsgId());
                            }catch(java.io.IOException e){throw new java.io.UncheckedIOException(e);}
                        }
                    });
                e.getApplicationContext().getBeansOfType(org.apache.rocketmq.spring.support.DefaultRocketMQListenerContainer.class)
                    .forEach((name,c)->{
                        System.out.println("LIVE_CONTAINER "+name+" "+c.getConsumerGroup()+" running="+c.isRunning());
                        c.getConsumer().getDefaultMQPushConsumerImpl().registerConsumeMessageHook(new org.apache.rocketmq.client.hook.ConsumeMessageHook(){
                            public String hookName(){return "live-diagnostics";}
                            public void consumeMessageBefore(org.apache.rocketmq.client.hook.ConsumeMessageContext context){
                                context.getMsgList().forEach(m->{
                                    if(!c.getConsumerGroup().equals("hm-seckill-v2-timer-probe"))return;
                                    try{
                                        var message=new com.hm.badminton.seckill.v2.mq.TimerProbeMessage.Codec(new com.fasterxml.jackson.databind.ObjectMapper())
                                            .decode(new String(m.getBody(),java.nio.charset.StandardCharsets.UTF_8));
                                        long received=System.currentTimeMillis();timers.add(new TimerObservation(c.getConsumer().getInstanceName(),message.probeId(),message.dueAt(),received));
                                        Long sent=timerSentNanos.get(message.probeId());
                                        System.out.println("LIVE_TIMER instance="+c.getConsumer().getInstanceName()+" probe="+message.probeId()+" deltaMs="+(received-message.dueAt())+" instant="+Instant.now().toEpochMilli()+" millis="+received+" elapsedMs="+(sent==null?-1:(System.nanoTime()-sent)/1_000_000)+" brokerStore="+m.getStoreTimestamp()+" brokerDequeue="+m.getProperty("TIMER_DEQUEUE_MS"));
                                    }catch(IllegalArgumentException ignored){}
                                });
                            }
                            public void consumeMessageAfter(org.apache.rocketmq.client.hook.ConsumeMessageContext context){
                                context.getMsgList().forEach(m->{try{
                                    String eventId=new com.fasterxml.jackson.databind.ObjectMapper().readTree(m.getBody()).path("eventId").asText();
                                    consumed.add(new Consumption(eventId,context.isSuccess()));
                                    deliveryEvidence.consumption(eventId,m.getProperty(org.apache.rocketmq.common.message.MessageConst.PROPERTY_UNIQ_CLIENT_MESSAGE_ID_KEYIDX),context.isSuccess());
                                }catch(java.io.IOException e){throw new java.io.UncheckedIOException(e);}});
                            }
                        });
                    });
            }
        }).run(args);
        if(app==null)app=started;
        return started;
    }
    long activity(long id) {
        activities.add(id);
        jdbc.update("insert into equipment(id,category_id,name,brand,cover_url,price,stock) values(?,1,'隔离测试球拍','test','',199.00,10)",id);
        jdbc.update("insert into seckill_equipment(id,equipment_id,seckill_price,stock,start_at,end_at,status,flow_version) values(?,?,99.00,0,?,?,1,2)",id,id,LocalDateTime.now().minusHours(1),LocalDateTime.now().plusHours(2));
        jdbc.update("insert into seckill_stock_v2(type,activity_id,product_id,total_stock,available_stock,status,created_at,updated_at) values(2,?,?,0,0,'PREPARING',utc(),utc())".replace("utc()","UTC_TIMESTAMP(3)"),id,id);
        app.getBean(SeckillV2InventoryService.class).allocateQuota(2,id,null,4,"live-allocate-"+id);
        jdbc.update("update seckill_stock_v2 set status='OPEN' where activity_id=?",id);
        app.getBean(SeckillV2RedisGateway.class).prepare(2,id,1,4,id,null,"99.00",Instant.now().minusSeconds(3600).toEpochMilli(),Instant.now().plusSeconds(7200).toEpochMilli());
        return id;
    }
    String token(long user){
        jdbc.update("insert ignore into users(id,email,username,password_hash,nickname) values(?,?,?,'disabled-test-password','隔离测试用户')",user,"test"+user+"@example.invalid","live"+user);
        String token="live-only-"+UUID.randomUUID();String key="login:token:"+token;tokenKeys.add(key);
        var redis=app.getBean(StringRedisTemplate.class);redis.opsForHash().putAll(key,Map.of("id",Long.toString(user),"city","西安"));redis.expire(key,Duration.ofHours(2));return token;
    }
    @Override public void close() throws Exception {
        List<AutoCloseable> releases=new ArrayList<>();
        if(app!=null){
            for(long id:activities)releases.add(()->{
                var redis=app.getBean(StringRedisTemplate.class);
                Set<String> keys=redis.keys("sk:v2:{2:"+id+"}*");if(keys!=null&&!keys.isEmpty())redis.delete(keys);
            });
            releases.add(()->{if(!tokenKeys.isEmpty())app.getBean(StringRedisTemplate.class).delete(tokenKeys);});
            releases.add(app::close);
        }
        releases.add(smtp::close);releases.add(this::dropSchema);
        // 2、Redis、应用、SMTP、数据库独立释放；一项失败不能阻断后续项，原错误和次级错误均保留。
        Exception failure=null;
        for(var release:releases)try{release.close();}catch(Exception e){if(failure==null)failure=e;else failure.addSuppressed(e);}
        if(failure!=null)throw failure;
    }
    private void dropSchema(){guardSchema(schema);new JdbcTemplate(admin).execute("drop database "+schema);}
    @SpringBootConfiguration
    @EnableAutoConfiguration
    @ComponentScan(basePackages="com.hm.badminton",excludeFilters=@ComponentScan.Filter(type=FilterType.REGEX,pattern={".*Test.*",".*HmBadmintonApplication",".*SeckillV2LiveFixture.*"}))
    @MapperScan("com.hm.badminton.mapper")
    @EnableScheduling
    @EnableTransactionManagement
    static class LiveApplication {}
}
