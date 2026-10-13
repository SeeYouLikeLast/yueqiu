package com.hm.badminton.seckill.v2;
import com.hm.badminton.seckill.v2.mq.*;
import com.hm.badminton.seckill.v2.api.SeckillV2Controller;
import com.hm.badminton.seckill.v2.service.*;
import com.hm.badminton.utils.UserContext;
import com.hm.badminton.dto.LoginUser;
import com.hm.badminton.common.GlobalExceptionHandler;
import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.mockito.Mockito.mock;
class SeckillV2BoundaryTest {
    UserContext users=new UserContext();
    @AfterEach void cleanup(){users.clear();}
    @Test void mqIdsAndMoneyStayStringsAndNumericIdsAreRejected() throws Exception {
        var m=new CreateOrderMessage(java.util.UUID.randomUUID().toString(),"4000000000000000001","7",2,"1","5",null,1,"99.00","CNY",1000,31000,1,"a".repeat(64));
        var codec=new SeckillV2MessageCodec(new com.fasterxml.jackson.databind.ObjectMapper());
        String payload=codec.encode(m);
        assertThat(payload).contains("\"orderId\":\"4000000000000000001\"","\"amount\":\"99.00\"");
        assertThat(codec.decode(payload)).isEqualTo(m);
        assertThatThrownBy(()->codec.decode(payload.replace("\"orderId\":\"4000000000000000001\"","\"orderId\":4000000000000000001"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->codec.decode(payload.replace("CREATE_ORDER","PAID_MAIL"))).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void everyReadEndpointRequiresIdentityAndSubmitRejectsUnexpectedFields() throws Exception {
        var mvc=MockMvcBuilders.standaloneSetup(new SeckillV2Controller(mock(SeckillV2AdmissionService.class),mock(SeckillV2QueryService.class),users))
            .setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(get("/seckill/v2/activities/2")).andExpect(status().isUnauthorized());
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
    @org.springframework.context.annotation.Configuration
    @org.springframework.web.servlet.config.annotation.EnableWebMvc
    @org.springframework.context.annotation.Import(SeckillV2Controller.class)
    static class DisabledWeb {}
}
