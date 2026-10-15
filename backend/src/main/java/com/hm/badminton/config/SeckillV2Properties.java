package com.hm.badminton.config;

import jakarta.validation.constraints.*;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

@Data
@Component
@Validated
@ConfigurationProperties(prefix = "hm.seckill-v2")
public class SeckillV2Properties {
    private boolean enabled = false;
    @Min(1) @Max(300) private int admissionTimeoutSeconds = 30;
    @Min(15) @Max(15) private int payTimeoutMinutes = 15;
    @Min(0) @Max(30) private int closeJitterMaxSeconds = 30;
    @Min(100) private long dispatchScanMillis = 1000;
    @Min(100) private long recoveryScanMillis = 5000;
    @Min(1) @Max(1000) private int batchSize = 100;
    @Min(1) private int publishLeaseSeconds = 30;
    @Min(60) private int mailSendLeaseSeconds = 60;
    @Min(60) private int mailRedriveAfterSeconds = 60;
    @Min(1) @Max(8) private int mailMaxSendAttempts = 8;
    @Min(1) @Max(300) private int retryMaxSeconds = 300;
    @Min(1) @Max(60) private int reconcileCooldownSeconds = 1;
    private boolean mockPaymentEnabled = true;
    @NotBlank private String mockPaymentKeyId = "mock-v1";
    private String mockPaymentSecret;
    @Min(1) @Max(16) private int createConsumerConcurrency = 4;
    @Min(1) @Max(16) private int timeoutConsumerConcurrency = 2;
    @Min(1) @Max(16) private int mailConsumerConcurrency = 2;

    @AssertTrue(message = "enabled mock payment requires an explicitly supplied secret")
    public boolean isMockSecretConfigured() {
        return !enabled || (mockPaymentSecret != null && !mockPaymentSecret.isBlank());
    }
}
