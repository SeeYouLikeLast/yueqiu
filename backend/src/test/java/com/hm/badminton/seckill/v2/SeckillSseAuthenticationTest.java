package com.hm.badminton.seckill.v2;

import com.hm.badminton.common.GlobalExceptionHandler;
import com.hm.badminton.constants.RedisConstants;
import com.hm.badminton.dto.LoginUser;
import com.hm.badminton.interceptor.*;
import com.hm.badminton.seckill.v2.events.*;
import com.hm.badminton.utils.UserContext;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.core.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SeckillSseAuthenticationTest {
    UserContext users=new UserContext(); SeckillEventHub hub; MockMvc mvc; StringRedisTemplate redis;
    @BeforeEach void setup(){
        users.clear();hub=new SeckillEventHub();redis=mock(StringRedisTemplate.class);
        HashOperations<String,Object,Object> hashes=mock(HashOperations.class);
        when(redis.opsForHash()).thenReturn(hashes);
        when(hashes.entries(anyString())).thenReturn(Map.of());
        when(hashes.entries(RedisConstants.LOGIN_USER_KEY+"valid")).thenReturn(Map.of("id","7"));
        mvc=MockMvcBuilders.standaloneSetup(new SeckillEventController(hub,users))
            .addInterceptors(new RefreshTokenInterceptor(users,redis,120,10),new LoginInterceptor(users))
            .setControllerAdvice(new GlobalExceptionHandler()).build();
    }
    @AfterEach void cleanup(){users.clear();hub.stop();}
    @Test void asyncHandoffClearsOwnerAndNextGuestCannotReuseTheirIdentity() throws Exception {
        mvc.perform(get("/seckill/v2/events").header("Authorization","Bearer valid"))
            .andExpect(status().isOk()).andExpect(request().asyncStarted());
        assertThat(users.current()).isEmpty();
        mvc.perform(get("/seckill/v2/events")).andExpect(status().isUnauthorized());
        mvc.perform(get("/seckill/v2/events").header("Authorization","Bearer expired"))
            .andExpect(status().isUnauthorized());
    }
    @Test void requestEntryDiscardsAnyStaleThreadIdentity() throws Exception {
        users.set(new LoginUser(7L,"","","",""));
        mvc.perform(get("/seckill/v2/events")).andExpect(status().isUnauthorized());
        users.set(new LoginUser(7L,"","","",""));
        mvc.perform(get("/seckill/v2/events").header("Authorization","Bearer expired"))
            .andExpect(status().isUnauthorized());
    }
    @Test void renewalFailureDoesNotPublishIdentityOnTheThread() throws Exception {
        when(redis.expire(anyString(),any(Duration.class))).thenThrow(new IllegalStateException("redis unavailable"));
        mvc.perform(get("/seckill/v2/events").header("Authorization","Bearer valid"))
            .andExpect(status().isInternalServerError());
        assertThat(users.current()).isEmpty();
    }
}
