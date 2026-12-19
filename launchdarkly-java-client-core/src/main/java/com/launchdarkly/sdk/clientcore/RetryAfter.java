package com.launchdarkly.sdk.clientcore;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Reads a {@code Retry-After} header, which data sources honor when retrying or parking after a failure
 * (DATASYSTEM 1.2.12.5, 1.2.15.1). Internal: not part of either SDK's public API.
 */
public final class RetryAfter {
    private RetryAfter() {}

    public static final String HEADER = "Retry-After";

    /** The longest wait a {@code Retry-After} can impose, so a bad value cannot look like stopping. */
    public static final long MAX_SERVER_DIRECTED_DELAY_MILLIS = 60 * 60 * 1000;

    /**
     * @param value     the header's value: whole seconds or an HTTP date; or null
     * @param nowMillis the current time, for a date
     * @return the wait in milliseconds, never negative, or null if the value is absent or unreadable
     */
    public static Long parseMillis(String value, long nowMillis) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        String v = value.trim();
        try {
            long seconds = Long.parseLong(v);
            return seconds < 0 ? null : seconds * 1000;
        } catch (NumberFormatException e) {
            // Not seconds, so an HTTP date (RFC 9110 5.6.7).
        }
        // java.time is missing from Android's API level 21. SimpleDateFormat is not thread-safe, so one per call.
        SimpleDateFormat format = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("GMT"));
        format.setLenient(false);
        try {
            Date at = format.parse(v);
            return Math.max(0, at.getTime() - nowMillis);
        } catch (ParseException e) {
            return null;
        }
    }

    /**
     * A delay that a {@code Retry-After} can lengthen but not shorten.
     *
     * @param delayMillis      the delay the SDK would use
     * @param retryAfterMillis the server's wait, or null
     * @return the longer of the two, with the server's wait capped at {@link #MAX_SERVER_DIRECTED_DELAY_MILLIS}
     */
    public static long atLeast(long delayMillis, Long retryAfterMillis) {
        return retryAfterMillis == null ? delayMillis
                : Math.max(delayMillis, Math.min(retryAfterMillis, MAX_SERVER_DIRECTED_DELAY_MILLIS));
    }
}
