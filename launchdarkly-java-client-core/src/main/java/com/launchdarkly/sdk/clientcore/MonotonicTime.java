package com.launchdarkly.sdk.clientcore;

import java.util.concurrent.TimeUnit;

/**
 * A point in time on the monotonic clock of {@link System#nanoTime()}. Changes to the system clock do not affect it.
 * The value has no meaning as a date, so it is only useful to compare with other {@code MonotonicTime} values.
 * Internal: not part of either SDK's public API.
 */
public final class MonotonicTime {
    private final long nanos;

    private MonotonicTime(long nanos) {
        this.nanos = nanos;
    }

    /**
     * The current time.
     *
     * @return the current time
     */
    public static MonotonicTime now() {
        return new MonotonicTime(System.nanoTime());
    }

    /**
     * A time with the given value of {@link System#nanoTime()}. Visible for testing.
     *
     * @param nanos the value of {@link System#nanoTime()}
     * @return the time
     */
    public static MonotonicTime ofNanos(long nanos) {
        return new MonotonicTime(nanos);
    }

    /**
     * The time after the given number of milliseconds.
     *
     * @param millis the milliseconds to add
     * @return the later time
     */
    public MonotonicTime plusMillis(long millis) {
        return new MonotonicTime(nanos + TimeUnit.MILLISECONDS.toNanos(millis));
    }

    /**
     * True if this time is before the other time.
     *
     * @param other the other time
     * @return true if this time is before the other time
     */
    public boolean isBefore(MonotonicTime other) {
        // The nanosecond count can overflow, so compare the difference instead of the counts.
        return nanos - other.nanos < 0;
    }

    /**
     * The nanoseconds from this time until the other time. It is negative if the other time is before this time.
     *
     * @param other the other time
     * @return the nanoseconds until the other time
     */
    public long nanosUntil(MonotonicTime other) {
        return other.nanos - nanos;
    }
}
