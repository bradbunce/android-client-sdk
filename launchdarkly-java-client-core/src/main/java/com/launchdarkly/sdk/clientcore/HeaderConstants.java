package com.launchdarkly.sdk.clientcore;

/**
 * HTTP header constants used by FDv2 data sources. Internal: not part of either SDK's public API.
 */
public abstract class HeaderConstants {
    private HeaderConstants() {}

    /** Set to {@code true} by the server to tell the SDK to fall back to FDv1. */
    public static final String FDV1_FALLBACK_HEADER = "x-ld-fd-fallback";

    /** How long, in whole seconds, the SDK stays on FDv1 after a fallback directive (CSFDV2 8.3). */
    public static final String FDV1_FALLBACK_TTL_HEADER = "x-ld-fd-fallback-ttl";

    /** The environment ID, for hooks and plugins. */
    public static final String ENVIRONMENT_ID_HEADER = "x-ld-envid";

    /** The longest fallback TTL the server can set: one hour (CSFDV2 8.3.3). */
    public static final long MAX_FDV1_FALLBACK_TTL_MILLIS = 60 * 60 * 1000;

    /**
     * Reads an {@code x-ld-fd-fallback-ttl} value.
     *
     * @param value the header's value, or null
     * @return the TTL in milliseconds, or null if the header is absent, unreadable, or outside one second to
     *         one hour, in which case the SDK uses its default (CSFDV2 8.3.4)
     */
    public static Long parseFDv1FallbackTtlMillis(String value) {
        if (value == null) {
            return null;
        }
        try {
            long seconds = Long.parseLong(value.trim());
            return seconds > 0 && seconds <= MAX_FDV1_FALLBACK_TTL_MILLIS / 1000 ? seconds * 1000 : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
