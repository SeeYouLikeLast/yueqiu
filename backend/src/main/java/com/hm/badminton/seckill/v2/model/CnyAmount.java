package com.hm.badminton.seckill.v2.model;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

public record CnyAmount(BigDecimal value) {
    public CnyAmount {
        Objects.requireNonNull(value, "amount");
        try { value = value.setScale(2, RoundingMode.UNNECESSARY); }
        catch (ArithmeticException e) { throw new IllegalArgumentException("amount must have at most two fractional digits", e); }
        if (value.signum() < 0 || value.compareTo(new BigDecimal("99999999.99")) > 0) {
            throw new IllegalArgumentException("amount is outside decimal(10,2)");
        }
    }
    public String currency() { return "CNY"; }
}
