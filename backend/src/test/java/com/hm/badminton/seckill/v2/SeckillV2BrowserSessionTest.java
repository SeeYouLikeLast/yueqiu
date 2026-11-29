package com.hm.badminton.seckill.v2;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** Explicit, temporary UI session. Only this test owns its application/schema/SMTP. */
@EnabledIfSystemProperty(named="seckillV2.browser",matches="true")
class SeckillV2BrowserSessionTest {
    @Test void serveDisposableBrowserFixture() throws Exception {
        try(var fixture=new SeckillV2LiveFixture()){
            fixture.start(8088);fixture.activity(93001);fixture.activity(93002);String token=fixture.token(93001);
            String email="test93001@example.invalid",code="629301";
            String codeKey="login:code:email:"+email;
            fixture.app.getBean(org.springframework.data.redis.core.StringRedisTemplate.class).opsForValue().set(codeKey,code,Duration.ofMinutes(15));
            fixture.tokenKeys.add(codeKey);
            // Test-only OTP: existing login form consumes it normally; no mail request or auth-code change.
            System.out.println("BROWSER_READY backend=http://127.0.0.1:8088 token="+token+" user=93001 loginEmail="+email+" loginCode="+code+" activities=93001,93002 schema="+fixture.schema+" smtp="+fixture.smtp.port());
            new CountDownLatch(1).await(Duration.ofMinutes(45).toMillis(),java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }
}
