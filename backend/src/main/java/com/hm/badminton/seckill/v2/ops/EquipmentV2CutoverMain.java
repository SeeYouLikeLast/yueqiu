package com.hm.badminton.seckill.v2.ops;

import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.hm.badminton.seckill.v2.mapper.*;
import com.hm.badminton.seckill.v2.service.*;
import com.hm.badminton.seckill.v2.support.*;
import com.hm.badminton.seckill.v2.redis.SeckillV2RedisGateway;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import java.time.Clock;
import java.util.List;

/** 独立运维进程：不启动 HTTP、定时补偿任务或 MQ 消费者；凭据仅从服务端环境读取。 */
public final class EquipmentV2CutoverMain {
    public static void main(String[] args) throws Exception {
        if(args.length!=1 || !List.of("prepare","publish","inspect").contains(args[0]))
            throw new IllegalArgumentException("Usage: prepare | publish | inspect");
        var source=new DriverManagerDataSource(System.getenv("MYSQL_URL"),System.getenv("MYSQL_USERNAME"),System.getenv("MYSQL_PASSWORD"));
        var db=new JdbcTemplate(source);var tx=new DataSourceTransactionManager(source);
        var factory=new MybatisSqlSessionFactoryBean();factory.setDataSource(source);
        var cfg=new MybatisConfiguration();cfg.setMapUnderscoreToCamelCase(true);cfg.addMappers("com.hm.badminton.seckill.v2.mapper");factory.setConfiguration(cfg);
        var session=new SqlSessionTemplate(factory.getObject());
        var stock=session.getMapper(SeckillStockMapper.class);var clock=new SeckillV2Clock(Clock.systemUTC());
        var inventory=new SeckillV2InventoryService(stock,session.getMapper(SeckillQuotaLogMapper.class),session.getMapper(SeckillQuotaSourceMapper.class),new SeckillV2IdAllocator(db,tx),clock);
        var tool=new EquipmentV2Cutover(db,tx,inventory,Clock.systemUTC());
        if(args[0].equals("prepare")){System.out.println("PREPARED "+tool.prepare());return;}
        var connection=new LettuceConnectionFactory(System.getenv().getOrDefault("REDIS_HOST","127.0.0.1"),Integer.parseInt(System.getenv().getOrDefault("REDIS_PORT","6379")));
        connection.setDatabase(Integer.parseInt(System.getenv().getOrDefault("REDIS_DATABASE","0")));
        connection.afterPropertiesSet();connection.start();
        try {
            var redis=new StringRedisTemplate(connection);var gateway=new SeckillV2RedisGateway(redis,new ObjectMapper());
            if(args[0].equals("publish")) {
                var window=tool.publish((id,product,quota,price,start,end)->{
                    String p=SeckillV2RedisGateway.prefix(2,id),e=p+":e:1";
                    if(gateway.gate(2,id)==null) gateway.prepare(2,id,1,quota,product,null,price,start,end);
                    // 重试只允许从未产生任何请求、库存未变的 PREPARING 池更新时间，不重置库存。
                    var script=new DefaultRedisScript<String>("""
                        if redis.call('GET',KEYS[2])~=ARGV[1] or redis.call('HGET',KEYS[1],'state')~='OPEN'
                          or redis.call('HGET',KEYS[1],'epoch')~='1' or redis.call('HGET',KEYS[1],'productId')~=ARGV[2]
                          or redis.call('HGET',KEYS[1],'inventoryId')~='' or redis.call('HGET',KEYS[1],'price')~=ARGV[3]
                          then return redis.error_reply('CUTOVER_GATE_CONFLICT') end
                        for i=3,6 do if redis.call('EXISTS',KEYS[i])~=0 then return redis.error_reply('CUTOVER_NOT_EMPTY') end end
                        redis.call('HSET',KEYS[1],'startAt',ARGV[4],'endAt',ARGV[5])
                        return 'READY'
                        """,String.class);
                    String result=redis.execute(script,List.of(p+":gate",e+":stock",e+":owners",e+":dispatch",e+":pending",p+":request-epochs"),Integer.toString(quota),Long.toString(product),price,Long.toString(start),Long.toString(end));
                    if(!"READY".equals(result))throw new IllegalStateException("Gate not ready");
                });
                System.out.println("PUBLISHED "+window);
            } else {
                var query=new SeckillV2QueryService(session.getMapper(SeckillActivityV2Mapper.class),stock,null,null,gateway,clock);
                // 运行与线上活动列表相同的查询逻辑，无需伪造用户会话或创建测试订单。
                System.out.println("ACTIVITIES "+new ObjectMapper().writeValueAsString(query.activities(2,null,null)));
            }
        } finally {connection.destroy();}
    }
}
