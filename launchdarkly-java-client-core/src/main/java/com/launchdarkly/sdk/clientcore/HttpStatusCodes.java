package com.launchdarkly.sdk.clientcore;

/**
 * How the SDKs treat HTTP error statuses. Internal: not part of either SDK's public API.
 */
public abstract class HttpStatusCodes {
    private HttpStatusCodes() {}

    /**
     * Tests whether an HTTP error status represents a condition that might resolve on its own if we retry.
     * @param statusCode the HTTP status
     * @return true if retrying makes sense; false if it should be considered a permanent failure
     */
    public static boolean isHttpErrorRecoverable(int statusCode) {
        if (statusCode >= 400 && statusCode < 500) {
            switch (statusCode) {
                case 400: // bad request
                case 408: // request timeout
                case 429: // too many requests
                    return true;
                default:
                    return false; // all other 4xx errors are unrecoverable
            }
        }
        return true;
    }

    /**
     * Tests whether an HTTP error status represents a condition that is unlikely to resolve on its own.
     * @param statusCode the HTTP status
     * @return true if the status is unlikely to change, such as a rejected credential; false otherwise
     */
    public static boolean isHttpErrorUnexpected(int statusCode) {
        return !isHttpErrorRecoverable(statusCode);
    }

    /**
     * Tests whether the events service refused an event payload for what it holds rather than for who sent
     * it: one it cannot read (400), too large for it (413), of a type it does not take (415), or read but
     * not accepted (422). Posting the same body again will not change the answer, though another body may
     * be taken.
     * @param statusCode the HTTP status
     * @return true for a refusal of the payload
     */
    public static boolean isEventPayloadRefused(int statusCode) {
        switch (statusCode) {
            case 400: // bad request
            case 413: // content too large
            case 415: // unsupported media type
            case 422: // unprocessable content
                return true;
            default:
                return false;
        }
    }
}
