package com.launchdarkly.sdk.clientcore;


import com.launchdarkly.sdk.fdv2.Selector;
import com.launchdarkly.sdk.internal.fdv2.payloads.FDv2Event;

import java.io.Closeable;
import java.util.List;
import java.util.concurrent.Future;

/**
 * Interface for making FDv2 polling requests. Internal: not part of either SDK's public API.
 * <p>
 * An implementation fetches a FDv2 payload from the LaunchDarkly server and returns a
 * {@link FDv2PayloadResponse} containing the list of raw {@link FDv2Event}s. The caller is
 * responsible for processing the events through {@link com.launchdarkly.sdk.internal.fdv2.sources.FDv2ProtocolHandler}.
 */
public interface FDv2Requestor extends Closeable {

    /**
     * Encapsulates the response from an FDv2 polling request.
     */
    final class FDv2PayloadResponse {
        private final List<FDv2Event> events;
        private final boolean successful;
        private final int statusCode;
        private final boolean fdv1Fallback;
        private final String environmentId;
        private final Long fdv1FallbackTtlMillis;
        private final Long retryAfterMillis;

        private FDv2PayloadResponse(
                List<FDv2Event> events,
                boolean successful,
                int statusCode,
                boolean fdv1Fallback,
                String environmentId,
                Long fdv1FallbackTtlMillis,
                Long retryAfterMillis) {
            this.events = events;
            this.successful = successful;
            this.statusCode = statusCode;
            this.fdv1Fallback = fdv1Fallback;
            this.environmentId = environmentId;
            this.fdv1FallbackTtlMillis = fdv1FallbackTtlMillis;
            this.retryAfterMillis = retryAfterMillis;
        }

        /** Creates a successful response with parsed events. */
        public static FDv2PayloadResponse success(List<FDv2Event> events, int statusCode, boolean fdv1Fallback) {
            return new FDv2PayloadResponse(events, true, statusCode, fdv1Fallback, null, null, null);
        }

        /**
         * Creates a successful 304 Not Modified response indicating no change since the
         * last request.
         */
        public static FDv2PayloadResponse notModified(boolean fdv1Fallback) {
            return new FDv2PayloadResponse(null, true, 304, fdv1Fallback, null, null, null);
        }

        /** Creates an unsuccessful response with the HTTP status code. */
        public static FDv2PayloadResponse failure(int statusCode, boolean fdv1Fallback) {
            return new FDv2PayloadResponse(null, false, statusCode, fdv1Fallback, null, null, null);
        }

        /** The parsed FDv2 events; null for 304 or unsuccessful responses. */
        public List<FDv2Event> getEvents() {
            return events;
        }

        /** True if the request succeeded (including 304 Not Modified). */
        public boolean isSuccess() {
            return successful;
        }

        /** The HTTP status code, e.g. 200, 304, 401, 500. */
        public int getStatusCode() {
            return statusCode;
        }

        /**
         * True if the server sent the {@code x-ld-fd-fallback: true} header, indicating
         * that the SDK should fall back to FDv1 data sources.
         */
        public boolean isFdv1Fallback() {
            return fdv1Fallback;
        }

        /** The environment ID from {@code x-ld-envid}, or null. */
        public String getEnvironmentId() {
            return environmentId;
        }

        /** The TTL from {@code x-ld-fd-fallback-ttl} in milliseconds, or null if absent or invalid. */
        public Long getFdv1FallbackTtlMillis() {
            return fdv1FallbackTtlMillis;
        }

        /**
         * This response with the server's headers.
         *
         * @param environmentId         the {@code x-ld-envid} value, or null
         * @param fdv1FallbackTtlMillis the parsed {@code x-ld-fd-fallback-ttl}, or null
         */
        public FDv2PayloadResponse withHeaders(String environmentId, Long fdv1FallbackTtlMillis) {
            return new FDv2PayloadResponse(events, successful, statusCode, fdv1Fallback, environmentId,
                    fdv1FallbackTtlMillis, retryAfterMillis);
        }

        /** The wait from a failure's {@code Retry-After} in milliseconds, or null. */
        public Long getRetryAfterMillis() {
            return retryAfterMillis;
        }

        /**
         * This response with a failure's {@code Retry-After}.
         *
         * @param retryAfterMillis the wait from {@link RetryAfter#parseMillis}, or null
         */
        public FDv2PayloadResponse withRetryAfterMillis(Long retryAfterMillis) {
            return new FDv2PayloadResponse(events, successful, statusCode, fdv1Fallback, environmentId,
                    fdv1FallbackTtlMillis, retryAfterMillis);
        }
    }

    /**
     * Issues an FDv2 polling request.
     * <p>
     * If {@code selector} is non-empty, its state is sent as the {@code basis} query parameter
     * so the server can return an incremental changeset rather than a full payload. If the
     * request returns 304, the returned response has {@link FDv2PayloadResponse#isSuccess()}
     * true and {@link FDv2PayloadResponse#getStatusCode()} == 304; no events are present.
     *
     * @param selector the current selector, used as the {@code basis} query parameter;
     *                 use {@link Selector#EMPTY} if none
     * @return a Future that completes with the response or with an exception on network failure
     */
    Future<FDv2PayloadResponse> poll(Selector selector);
}
