package com.launchdarkly.sdk.clientcore;

import java.io.Closeable;

/**
 * Fetches the current context's flags from the FDv1 polling endpoint, for the FDv1 fallback synchronizer.
 * The SDK binds the context and the transport. Internal: not part of either SDK's public API.
 */
public interface FDv1Fetcher extends Closeable {
    /** Receives the outcome of one fetch. Exactly one method is called, on any thread. */
    interface Callback {
        /**
         * @param json          the response body: a JSON object of flags keyed by flag key
         * @param environmentId the environment ID from {@code x-ld-envid}, or null
         */
        void onSuccess(String json, String environmentId);

        /** @param json the response body: a JSON object of flags keyed by flag key */
        default void onSuccess(String json) {
            onSuccess(json, null);
        }

        /**
         * @param error            the failure; an HTTP status error is one that
         *                         {@link SourceFailures#responseCodeOf} knows
         * @param retryAfterMillis the wait from the response's {@code Retry-After}, or null
         */
        void onError(Throwable error, Long retryAfterMillis);

        /**
         * @param error the failure; an HTTP status error is one that {@link SourceFailures#responseCodeOf}
         *              knows
         */
        default void onError(Throwable error) {
            onError(error, null);
        }
    }

    void fetch(Callback callback);
}
