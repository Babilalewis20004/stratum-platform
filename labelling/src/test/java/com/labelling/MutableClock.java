package com.labelling;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Real time plus an offset that tests push forward: a one-day timeout takes no time at all.
 * Tests that measure exact delays freeze it, so a slow machine can't eat into them.
 */
public class MutableClock extends Clock {

    private final AtomicReference<Duration> offset = new AtomicReference<>(Duration.ZERO);
    private final AtomicReference<Instant> frozenAt = new AtomicReference<>();

    public void advance(Duration d) {
        offset.updateAndGet(o -> o.plus(d));
    }

    /** Stops real time: from now on only {@link #advance} moves the clock. */
    public void freeze() {
        frozenAt.set(Instant.now().truncatedTo(ChronoUnit.MICROS)); // Postgres keeps microseconds
    }

    /** Back to real time (which has moved on meanwhile, so the clock never goes backwards). */
    public void unfreeze() {
        frozenAt.set(null);
    }

    @Override
    public Instant instant() {
        Instant base = frozenAt.get();
        return (base != null ? base : Instant.now()).plus(offset.get());
    }

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return this;
    }
}
