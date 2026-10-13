package com.hm.badminton.seckill.v2.support;

import java.time.*;
import java.time.temporal.ChronoUnit;

/** UTC LocalDateTime avoids reinterpreting v2 timestamps through the legacy JDBC timezone. */
public final class SeckillV2Clock {
    private final Clock clock;
    public SeckillV2Clock(Clock clock) { this.clock = java.util.Objects.requireNonNull(clock); }
    public Instant now() { return clock.instant().truncatedTo(ChronoUnit.MILLIS); }
    public LocalDateTime utcNow() { return LocalDateTime.ofInstant(now(), ZoneOffset.UTC); }
    public static LocalDateTime toUtc(Instant instant) { return LocalDateTime.ofInstant(instant.truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC); }
    public static Instant toInstant(LocalDateTime utc) { return utc.toInstant(ZoneOffset.UTC); }
}
