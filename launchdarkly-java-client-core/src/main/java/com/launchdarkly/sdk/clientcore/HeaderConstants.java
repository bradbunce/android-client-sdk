package com.launchdarkly.sdk.clientcore;

/**
 * HTTP header constants used by FDv2 data sources. Internal: not part of either SDK's public API.
 */
public abstract class HeaderConstants {
    private HeaderConstants() {}

    /** Set to {@code true} by the server to tell the SDK to fall back to FDv1. */
    public static final String FDV1_FALLBACK_HEADER = "x-ld-fd-fallback";
}
