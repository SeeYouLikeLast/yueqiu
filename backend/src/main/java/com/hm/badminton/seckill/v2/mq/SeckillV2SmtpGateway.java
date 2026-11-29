package com.hm.badminton.seckill.v2.mq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.MimeMessage;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.mail.MailProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mail.MailException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;

@Component
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillV2SmtpGateway implements SeckillV2MailGateway {
    private final JavaMailSenderImpl sender;private final ObjectMapper json;private final boolean configured;
    @Autowired public SeckillV2SmtpGateway(MailProperties mail,ObjectMapper json){this(mail,json,new JavaMailSenderImpl());}
    SeckillV2SmtpGateway(MailProperties mail,ObjectMapper json,JavaMailSenderImpl ownSender){
        this.json=json;this.sender=ownSender;
        sender.setHost(mail.getHost());sender.setPort(mail.getPort()==null?-1:mail.getPort());
        sender.setProtocol(mail.getProtocol()==null?"smtp":mail.getProtocol());
        sender.setUsername(mail.getUsername());sender.setPassword(mail.getPassword());
        sender.setDefaultEncoding(StandardCharsets.UTF_8.name());
        Properties props=new Properties();mail.getProperties().forEach(props::setProperty);
        String protocol=sender.getProtocol().toLowerCase(java.util.Locale.ROOT);
        // 1、只在 v2 自有 sender 上设置实际协议的三项 10 秒超时；登录验证码 sender 的配置保持独立。
        props.setProperty("mail."+protocol+".connectiontimeout","10000");
        props.setProperty("mail."+protocol+".timeout","10000");
        props.setProperty("mail."+protocol+".writetimeout","10000");
        sender.setJavaMailProperties(props);
        configured=mail.getHost()!=null&&!mail.getHost().isBlank()&&mail.getUsername()!=null&&
            !mail.getUsername().isBlank()&&mail.getPassword()!=null&&!mail.getPassword().isBlank();
    }
    @Override public boolean configured(){return configured;}
    @Override public String send(Mail mail){
        if(!configured)throw new Transient("SMTP_UNCONFIGURED");
        String html=render(mail.templateData());
        String messageId="<"+mail.eventId().replace(':','.')+"@hm-seckill-v2>";
        try {
            MimeMessage message=new MimeMessage(sender.getSession()){
                @Override protected void updateMessageID() throws MessagingException {setHeader("Message-ID",messageId);}
            };
            MimeMessageHelper helper=new MimeMessageHelper(message,false,StandardCharsets.UTF_8.name());
            helper.setFrom(sender.getUsername(),"约个球");
            helper.setTo(mail.recipient());helper.setSubject(mail.subject());helper.setText(html,true);
            sender.send(message);
            return messageId;
        }catch(MessagingException|java.io.UnsupportedEncodingException e){throw new Permanent("MAIL_MESSAGE_INVALID");}
         catch(MailException e){throw classify(e);}
    }
    private String render(String data){
        try {
            JsonNode root=json.readTree(data);
            if(root==null||!root.isObject())throw new IllegalArgumentException();
            String order=field(root,"orderNo"),product=field(root,"productName"),amount=field(root,"amount");
            String currency=field(root,"currency"),paid=field(root,"paidAt");
            // 2、冻结快照仍视为不可信文本；写入 HTML 的每个字段均进行实体转义。
            return "<html><body><h2>付款成功</h2><p>订单："+escape(order)+"</p><p>商品："+escape(product)+
                "</p><p>金额："+escape(amount)+" "+escape(currency)+"</p><p>付款时间："+escape(paid)+"</p></body></html>";
        }catch(Exception e){throw new Permanent("MAIL_TEMPLATE_INVALID");}
    }
    private static String field(JsonNode root,String name){
        if(!root.path(name).isTextual())throw new IllegalArgumentException();
        return root.path(name).asText();
    }
    private static String escape(String value){return HtmlUtils.htmlEscape(value);}
    private RuntimeException classify(Throwable error){
        // 3、明确 4xx 可重试、5xx/无效地址永久失败；发起发送后的超时或未分类断连视为受理不明。
        java.util.ArrayDeque<Throwable> pending=new java.util.ArrayDeque<>();pending.add(error);
        java.util.Set<Throwable> seen=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        while(!pending.isEmpty()){
            Throwable cause=pending.removeFirst();if(!seen.add(cause))continue;
            int reply=smtpReply(cause);
            if(reply>=500&&reply<600)return new Permanent("SMTP_5XX");
            if(reply>=400&&reply<500)return new Transient("SMTP_4XX");
            if(cause instanceof SendFailedException failed&&failed.getInvalidAddresses()!=null&&failed.getInvalidAddresses().length>0)
                return new Permanent("SMTP_ADDRESS_REJECTED");
            if(cause instanceof ConnectException||cause instanceof UnknownHostException)return new Transient("SMTP_CONNECT_FAILED");
            if(cause instanceof SocketTimeoutException)return new Ambiguous("SMTP_RESPONSE_UNKNOWN");
            if(cause instanceof MailSendException send)for(Exception item:send.getMessageExceptions())pending.add(item);
            Throwable next=next(cause);if(next!=null)pending.add(next);
        }
        return new Ambiguous("SMTP_RESPONSE_UNKNOWN");
    }
    private static Throwable next(Throwable cause){
        if(cause instanceof MessagingException m&&m.getNextException()!=null&&m.getNextException()!=cause)return m.getNextException();
        return cause.getCause()==cause?null:cause.getCause();
    }
    private static int smtpReply(Throwable cause){
        if(!cause.getClass().getSimpleName().startsWith("SMTP"))return 0;
        try {return (int)cause.getClass().getMethod("getReturnCode").invoke(cause);}
        catch(Exception ignored){return 0;}
    }
}
