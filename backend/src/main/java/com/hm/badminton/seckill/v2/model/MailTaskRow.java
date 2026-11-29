package com.hm.badminton.seckill.v2.model;

import lombok.Data;
import lombok.EqualsAndHashCode;
import java.time.LocalDateTime;
import java.math.BigDecimal;
import com.hm.badminton.seckill.v2.model.V2States.*;

/** Typed persistence snapshot; services validate commands and SQL guards enforce transitions. */
@Data
@EqualsAndHashCode(callSuper = true)
public class MailTaskRow extends V2AuditRow {
    private Long id;
    private String eventId;
    private String eventType;
    private Long orderId;
    private Long userId;
    private String recipient;
    private String subject;
    private String templateCode;
    private Integer templateVersion;
    private String templateData;
    private PublishState publishState;
    private Integer publishAttempts;
    private LocalDateTime nextPublishAt;
    private LocalDateTime lastPublishedAt;
    private String brokerMessageId;
    private String publishLeaseToken;
    private LocalDateTime publishLeaseUntil;
    private DeliveryState deliveryState;
    private Integer sendAttempts;
    private LocalDateTime nextSendAt;
    private String sendLeaseToken;
    private LocalDateTime sendLeaseUntil;
    private String providerMessageId;
    private LocalDateTime sentAt;
    private String lastErrorCode;
    private String lastErrorMessage;
    private Long version;
}
