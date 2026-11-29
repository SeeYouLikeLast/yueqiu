package com.hm.badminton.seckill.v2;
import com.hm.badminton.seckill.v2.mq.*;
import com.hm.badminton.seckill.v2.api.SeckillV2Controller;
import com.hm.badminton.seckill.v2.service.*;
import com.hm.badminton.utils.UserContext;
import com.hm.badminton.dto.LoginUser;
import com.hm.badminton.common.GlobalExceptionHandler;
import com.hm.badminton.common.BusinessException;
import com.hm.badminton.seckill.v2.model.RequestRow;
import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.mockito.Mockito.*;
class SeckillV2BoundaryTest {
    UserContext users=new UserContext();
    @AfterEach void cleanup(){users.clear();}
    @Test void realWebConfigurationOnlyOpensActivityBrowsing() throws Exception {
        var app=new org.springframework.web.context.support.AnnotationConfigWebApplicationContext();
        app.setServletContext(new org.springframework.mock.web.MockServletContext());
        app.register(PublicActivitiesWeb.class); app.refresh();
        try {
            var mvc=MockMvcBuilders.webAppContextSetup(app).build();
            mvc.perform(get("/seckill/v2/activities/2")).andExpect(status().isOk());
            mvc.perform(get("/seckill/v2/orders").param("type","2")).andExpect(status().isUnauthorized());
            mvc.perform(post("/seckill/v2/2/7/requests").contentType("application/json").content("{}"))
                .andExpect(status().isUnauthorized());
        } finally {app.close();}
    }
    @org.springframework.context.annotation.Configuration
    @org.springframework.web.servlet.config.annotation.EnableWebMvc
    @org.springframework.context.annotation.Import(com.hm.badminton.config.WebConfig.class)
    static class PublicActivitiesWeb {
        @org.springframework.context.annotation.Bean UserContext users(){return new UserContext();}
        @org.springframework.context.annotation.Bean com.hm.badminton.config.CorsProperties cors(){return new com.hm.badminton.config.CorsProperties();}
        @org.springframework.context.annotation.Bean com.hm.badminton.interceptor.LoginInterceptor login(UserContext u){
            return new com.hm.badminton.interceptor.LoginInterceptor(u);
        }
        @org.springframework.context.annotation.Bean com.hm.badminton.interceptor.RefreshTokenInterceptor refresh(UserContext u){
            return new com.hm.badminton.interceptor.RefreshTokenInterceptor(u,null,120,10);
        }
        @org.springframework.context.annotation.Bean SeckillV2Controller controller(UserContext u){
            return new SeckillV2Controller(mock(SeckillV2AdmissionService.class),mock(SeckillV2QueryService.class),u);
        }
    }
    @Test void mqIdsAndMoneyStayStringsAndNumericIdsAreRejected() throws Exception {
        var m=new CreateOrderMessage(java.util.UUID.randomUUID().toString(),"4000000000000000001","7",2,"1","5",null,1,"99.00","CNY",1000,31000,1,"a".repeat(64));
        var codec=new SeckillV2MessageCodec(new com.fasterxml.jackson.databind.ObjectMapper());
        String payload=codec.encode(m);
        assertThat(payload).contains("\"orderId\":\"4000000000000000001\"","\"amount\":\"99.00\"");
        assertThat(codec.decode(payload)).isEqualTo(m);
        assertThat(codec.decode(payload.replace("\"traceId\":\""+m.requestId()+"\"","\"traceId\":\"independent-correlation\""))).isEqualTo(m);
        assertThatThrownBy(()->codec.decode(payload.replace("create:"+m.requestId(),"create:other"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->codec.decode(payload.replace("\"orderId\":\"4000000000000000001\"","\"orderId\":4000000000000000001"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->codec.decode(payload.replace("CREATE_ORDER","PAID_MAIL"))).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void activitiesArePublicWhilePrivateReadsAndSubmitRequireIdentity() throws Exception {
        var mvc=MockMvcBuilders.standaloneSetup(new SeckillV2Controller(mock(SeckillV2AdmissionService.class),mock(SeckillV2QueryService.class),users))
            .setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(get("/seckill/v2/activities/2")).andExpect(status().isOk());
        mvc.perform(post("/seckill/v2/2/1/requests").contentType("application/json").content("{}"))
            .andExpect(status().isUnauthorized());
        mvc.perform(get("/seckill/v2/orders/4000000000000000001")).andExpect(status().isUnauthorized());
        mvc.perform(get("/seckill/v2/orders").param("type","2")).andExpect(status().isUnauthorized());
        mvc.perform(get("/seckill/v2/2/1/requests/"+java.util.UUID.randomUUID())).andExpect(status().isUnauthorized());
        users.set(new LoginUser(7L,"","","",""));
        for(String extra: new String[]{"\"amount\":\"0.00\"","\"quantity\":1","\"userId\":\"8\""})
            mvc.perform(post("/seckill/v2/2/1/requests").contentType("application/json")
                .content("{\"requestId\":\""+java.util.UUID.randomUUID()+"\","+extra+"}"))
                .andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/seckill/v2/2/1/requests").contentType("application/json").content("{\"requestId\":7}"))
            .andExpect(status().isUnprocessableEntity());
    }
    @Test void disabledV2HasNoRegisteredUserRoutes() throws Exception {
        var app=new org.springframework.web.context.support.AnnotationConfigWebApplicationContext();
        app.setServletContext(new org.springframework.mock.web.MockServletContext());
        app.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("test",
            java.util.Map.of("hm.seckill-v2.enabled","false")));
        app.register(DisabledWeb.class); app.refresh();
        try {
            assertThat(app.getBeansOfType(SeckillV2Controller.class)).isEmpty();
            var mvc=MockMvcBuilders.webAppContextSetup(app).build();
            mvc.perform(get("/seckill/v2/activities/2")).andExpect(status().isNotFound());
        } finally {app.close();}
    }
    @Test void foreignSubmitIs404WhileAcceptedResultIs202() throws Exception {
        users.set(new LoginUser(7L,"","","",""));
        var activities=mock(com.hm.badminton.seckill.v2.mapper.SeckillActivityV2Mapper.class);
        var stocks=mock(com.hm.badminton.seckill.v2.mapper.SeckillStockMapper.class);
        var requests=mock(com.hm.badminton.seckill.v2.mapper.SeckillRequestMapper.class);
        var redis=mock(com.hm.badminton.seckill.v2.redis.SeckillV2RedisGateway.class);
        var publisher=mock(SeckillV2CreatePublisher.class);
        var ids=mock(com.hm.badminton.seckill.v2.support.SeckillV2IdAllocator.class);
        var query=mock(SeckillV2QueryService.class);
        var clock=new com.hm.badminton.seckill.v2.support.SeckillV2Clock(java.time.Clock.fixed(
            java.time.Instant.parse("2026-10-13T03:00:00Z"),java.time.ZoneOffset.UTC));
        var admission=new SeckillV2AdmissionService(activities,stocks,requests,redis,publisher,ids,query,clock,
            new com.hm.badminton.config.SeckillV2Properties());
        var mvc=MockMvcBuilders.standaloneSetup(new SeckillV2Controller(admission,query,users))
            .setControllerAdvice(new GlobalExceptionHandler()).build();
        String foreign=java.util.UUID.randomUUID().toString();
        var row=new RequestRow();row.setRequestId(foreign);row.setUserId(8L);row.setType(2);row.setActivityId(1L);
        when(requests.select(foreign)).thenReturn(row);
        mvc.perform(post("/seckill/v2/2/1/requests").contentType("application/json")
            .content("{\"requestId\":\""+foreign+"\"}"))
            .andExpect(status().isNotFound());
        String accepted=java.util.UUID.randomUUID().toString();
        when(requests.select(accepted)).thenReturn(null);
        when(activities.select(2,1)).thenReturn(activity());
        when(stocks.select(2,1)).thenReturn(stock());
        when(redis.gate(2,1)).thenReturn(new com.hm.badminton.seckill.v2.redis.SeckillV2RedisGateway.Gate(
            "OPEN",1,"5","","99.00",0,Long.MAX_VALUE));
        when(ids.nextId()).thenReturn(4000000000000000001L);
        when(redis.reserve(any())).thenReturn(new com.hm.badminton.seckill.v2.redis.SeckillV2RedisGateway.Result(
            "ACCEPTED",accepted,"4000000000000000001","RESERVED"));
        var reads=new java.util.concurrent.atomic.AtomicInteger();
        when(redis.readExisting(eq(2),eq(1L),eq(accepted))).thenAnswer(i-> {
            if(reads.getAndIncrement()==0) return null;
            return
            new com.hm.badminton.seckill.v2.redis.SeckillV2RedisGateway.Receipt(
                new CreateOrderMessage(accepted,"4000000000000000001","7",2,"1","5",null,1,"99.00","CNY",
                    java.time.Instant.parse("2026-10-13T03:00:00Z").toEpochMilli(),
                    java.time.Instant.parse("2026-10-13T03:00:30Z").toEpochMilli(),1,
                    java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(
                        ("7:2:1:"+accepted).getBytes(java.nio.charset.StandardCharsets.UTF_8)))),"RESERVED");});
        when(query.receipt(any(),anyString())).thenAnswer(i-> {
            CreateOrderMessage m=i.getArgument(0);
            return new SeckillV2QueryService.RequestVO(m.requestId(),m.type(),m.activityId(),i.getArgument(1),null,null,
                m.admissionExpireAt(),1000,m.admittedAt(),false);
        });
        when(redis.claim(any(),anyString(),anyLong(),anyLong())).thenReturn(true);
        when(publisher.send(any())).thenReturn(SeckillV2CreatePublisher.State.ACK);
        doThrow(new IllegalStateException("redis timeout")).when(redis).published(any(),anyString(),anyLong(),eq(true));
        mvc.perform(post("/seckill/v2/2/1/requests").contentType("application/json")
            .content("{\"requestId\":\""+accepted+"\"}"))
            .andExpect(status().isAccepted()).andExpect(jsonPath("$.data.state").value("CONFIRMING"));
    }
    private static com.hm.badminton.seckill.v2.model.ActivityRow activity() {
        var a=new com.hm.badminton.seckill.v2.model.ActivityRow();
        a.setStatus(1);a.setProductId(5L);a.setSeckillPrice(new java.math.BigDecimal("99.00"));
        a.setStartAt(java.time.LocalDateTime.of(2026,10,13,10,0));
        a.setEndAt(java.time.LocalDateTime.of(2026,10,13,12,0));return a;
    }
    private static com.hm.badminton.seckill.v2.model.StockRow stock() {
        var s=new com.hm.badminton.seckill.v2.model.StockRow();s.setStatus(com.hm.badminton.seckill.v2.model.V2States.ActivityState.OPEN);
        s.setProductId(5L);s.setCacheEpoch(1L);return s;
    }
    @org.springframework.context.annotation.Configuration
    @org.springframework.web.servlet.config.annotation.EnableWebMvc
    @org.springframework.context.annotation.Import(SeckillV2Controller.class)
    static class DisabledWeb {}
}
