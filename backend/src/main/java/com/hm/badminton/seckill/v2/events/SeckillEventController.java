package com.hm.badminton.seckill.v2.events;
import com.hm.badminton.utils.UserContext;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
@RestController
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillEventController {
    private final SeckillEventHub hub;private final UserContext users;
    public SeckillEventController(SeckillEventHub hub,UserContext users){this.hub=hub;this.users=users;}
    @GetMapping(value="/seckill/v2/events",produces="text/event-stream")
    public SseEmitter events(HttpServletResponse response){
        long user=users.requireUserId();
        response.setHeader("Cache-Control","no-store");response.setHeader("X-Accel-Buffering","no");
        return hub.connect(user);
    }
}
