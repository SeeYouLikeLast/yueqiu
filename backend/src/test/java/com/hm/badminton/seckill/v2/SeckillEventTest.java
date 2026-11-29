package com.hm.badminton.seckill.v2;

import com.hm.badminton.seckill.v2.events.*;
import com.hm.badminton.utils.UserContext;
import com.hm.badminton.dto.LoginUser;
import com.hm.badminton.common.GlobalExceptionHandler;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.datasource.embedded.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.assertj.core.api.Assertions.*;

class SeckillEventTest {
    SeckillEventHub hub; UserContext users; MockMvc mvc; EmbeddedDatabase db; TransactionTemplate tx;
    @BeforeEach void setup(){
        hub=new SeckillEventHub();users=new UserContext();
        mvc=MockMvcBuilders.standaloneSetup(new SeckillEventController(hub,users)).setControllerAdvice(new GlobalExceptionHandler()).build();
        db=new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        tx=new TransactionTemplate(new DataSourceTransactionManager(db));
    }
    @AfterEach void cleanup(){users.clear();hub.stop();db.shutdown();}
    MvcResult connect(long user) throws Exception {
        users.set(new LoginUser(user,"","","",""));
        var r=mvc.perform(get("/seckill/v2/events")).andExpect(status().isOk()).andExpect(request().asyncStarted()).andReturn();
        await(r,"event:ready");return r;
    }
    void await(MvcResult r,String text) throws Exception {
        long end=System.nanoTime()+2_000_000_000L;
        while(!r.getResponse().getContentAsString().contains(text) && System.nanoTime()<end)Thread.sleep(10);
        assertThat(r.getResponse().getContentAsString()).contains(text);
    }
    @Test void committedChangesNotifyOnlyTheirOwner() throws Exception {
        var owner=connect(7);var other=connect(8);
        tx.executeWithoutResult(s->{hub.changed(7,"request-1","order-1");
            assertThat(new String(owner.getResponse().getContentAsByteArray(),java.nio.charset.StandardCharsets.UTF_8)).doesNotContain("seckill.changed");});
        await(owner,"order-1");
        assertThat(other.getResponse().getContentAsString()).doesNotContain("seckill.changed");
    }
    @Test void rollbackAndNonTransactionalCallsNeverNotify() throws Exception {
        var r=connect(7);
        tx.executeWithoutResult(s->{hub.changed(7,"rolled-back","1");s.setRollbackOnly();});
        hub.changed(7,"outside-tx","2");
        tx.executeWithoutResult(s->hub.changed(7,"committed","3"));
        await(r,"committed");
        assertThat(r.getResponse().getContentAsString()).doesNotContain("rolled-back","outside-tx");
    }
    @Test void guestsCannotSubscribeAndConnectionCountIsBounded() throws Exception {
        mvc.perform(get("/seckill/v2/events")).andExpect(status().isUnauthorized());
        connect(7);connect(7);connect(7);
        mvc.perform(get("/seckill/v2/events")).andExpect(status().isTooManyRequests());
    }
    @Test void rejectedNotificationWorkDoesNotBreakCommittedTransaction(){
        hub.stop();
        assertThatCode(()->tx.executeWithoutResult(s->hub.changed(7,"request","order"))).doesNotThrowAnyException();
        assertThat(hub.droppedNotifications()).isEqualTo(1);
    }
}
