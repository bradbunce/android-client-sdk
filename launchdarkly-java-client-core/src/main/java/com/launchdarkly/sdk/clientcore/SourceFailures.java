package com.launchdarkly.sdk.clientcore;

/**
 * Makes the exceptions core's FDv2 code reports, so that each SDK reports its own public failure types.
 * Internal: not part of either SDK's public API.
 */
public interface SourceFailures {
    /** Why a source failed, other than an HTTP status. */
    enum Kind {
        NETWORK_FAILURE,
        INVALID_RESPONSE_BODY,
        UNKNOWN_ERROR
    }

    /**
     * @param cause the underlying exception, or null
     */
    Exception failure(String message, Throwable cause, Kind kind);

    /**
     * @param cause the underlying exception, or null
     * @param retryable whether the status is one that might pass if retried
     */
    Exception invalidResponseCode(String message, Throwable cause, int responseCode, boolean retryable);

    /**
     * @return the HTTP status of a failure {@link #invalidResponseCode} made, or -1 for any other
     */
    int responseCodeOf(Throwable failure);
}
