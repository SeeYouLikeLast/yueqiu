package com.hm.badminton.seckill.v2.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.seckill.v2.model.OrderRow;
import com.hm.badminton.seckill.v2.support.SeckillV2Ids;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Narrow T-pay mail contract; MQ3 publishing and SMTP delivery belong to the mail worker. */
@Repository
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2MailTaskRepository {
    private static final Pattern RECIPIENT=Pattern.compile("^[A-Za-z0-9_+%-]+(?:\\.[A-Za-z0-9_+%-]+)*@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,63}$");
    private final JdbcTemplate jdbc; private final ObjectMapper json=new ObjectMapper();
    public SeckillV2MailTaskRepository(JdbcTemplate jdbc) {this.jdbc=jdbc;}
    public void createPaidTask(long id,OrderRow order,LocalDateTime paidAt,LocalDateTime now) {
        String email=jdbc.query("select email from users where id=?",rs->rs.next()?rs.getString(1):null,order.getUserId());
        String skipReason=email==null || email.isBlank()?"EMAIL_MISSING":
            email.length()>128 || !RECIPIENT.matcher(email).matches() || email.contains("..")?"EMAIL_INVALID":null;
        try {
            String product=json.readTree(order.getProductSnapshot()).path("productName").asText("");
            String payload=json.writeValueAsString(Map.of("orderNo",order.getOrderNo(),"productName",product,
                "amount",order.getAmount().toPlainString(),"currency",order.getCurrency(),"paidAt",paidAt.toString()));
            // 1、邮件收件人和模板数据在 T-pay 内冻结；插入失败必须回滚整个付款确认。
            if(jdbc.update("insert into seckill_mail_task(id,event_id,event_type,order_id,user_id,recipient,subject,"+
                "template_code,template_version,template_data,delivery_state,next_publish_at,last_error_code,created_at,updated_at) "+
                "values(?,?,'SECKILL_PAID_MAIL',?,?,?,'秒杀订单支付成功','SECKILL_PAID',1,?,?,?,?,?,?)",
                id,SeckillV2Ids.paidMailEvent(order.getId()),order.getId(),order.getUserId(),skipReason==null?email:null,
                payload,skipReason==null?"WAITING":"SKIPPED",skipReason==null?now:null,skipReason,now,now)!=1)
                throw new IllegalStateException("mail task insert failed");
        } catch(RuntimeException e) {throw e;}
          catch(Exception e) {throw new IllegalStateException("invalid paid mail snapshot",e);}
    }
}
