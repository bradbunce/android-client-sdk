package com.launchdarkly.sdk.clientcore;

/**
 * Request paths of the events service for client-side SDKs. Internal: not part of either SDK's public API.
 */
public abstract class EventPaths {
    private EventPaths() {}

    /** Where analytics events go. */
    public static final String ANALYTICS_EVENTS_REQUEST_PATH = "/mobile/events/bulk";

    /** Where diagnostic events go. */
    public static final String DIAGNOSTIC_EVENTS_REQUEST_PATH = "/mobile/events/diagnostic";
}
