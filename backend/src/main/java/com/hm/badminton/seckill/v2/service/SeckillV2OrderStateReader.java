package com.hm.badminton.seckill.v2.service;

import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2OrderStateReader {
    public record State(String paymentId,String paymentStatus,String refundStatus,String emailStatus,boolean releasePending){}
    private final JdbcTemplate jdbc;
    public SeckillV2OrderStateReader(JdbcTemplate jdbc){this.jdbc=jdbc;}
    public State read(long orderId){
        List<State> rows=jdbc.query("select p.id,p.status,m.delivery_state,"+
            "(select r.status from seckill_refund_v2 r where r.order_id=o.id order by r.id desc limit 1),"+
            "q.redis_action,q.redis_sync_state from seckill_order_v2 o "+
            "left join seckill_payment_v2 p on p.order_id=o.id "+
            "left join seckill_mail_task m on m.order_id=o.id and m.event_type='SECKILL_PAID_MAIL' "+
            "left join seckill_request_v2 q on q.request_id=o.request_id where o.id=?",
            (rs,n)->new State(rs.getObject(1)==null?null:Long.toString(rs.getLong(1)),rs.getString(2),rs.getString(4),
                rs.getString(3)==null?"NOT_CREATED":rs.getString(3),
                "RELEASE".equals(rs.getString(5)) && "PENDING".equals(rs.getString(6))),orderId);
        if(rows.isEmpty())throw new IllegalStateException("order state missing");return rows.getFirst();
    }
}
