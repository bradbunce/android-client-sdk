package com.launchdarkly.sdk.clientcore;

import java.io.IOException;
import java.util.Locale;

import okhttp3.Interceptor;
import okhttp3.Response;

/**
 * The stream's content-type check. A successful stream response must be {@code text/event-stream}; anything
 * else, such as an HTML page from a captive portal or a misconfigured proxy, fails the connection as a
 * {@code normal} failure (RETRY 1.6.2), so the stream reconnects with backoff. Internal: not part of either
 * SDK's public API.
 */
final class StreamContentType {
    private StreamContentType() {}

    /** Thrown from the HTTP layer when a successful stream response is not {@code text/event-stream}. */
    static final class UnexpectedContentTypeException extends IOException {
        private static final long serialVersionUID = 1L;

        UnexpectedContentTypeException(String contentType) {
            super("stream response had content type \"" + contentType + "\", expected text/event-stream");
        }
    }

    /** Fails a successful response whose content type is not {@code text/event-stream}. */
    static final Interceptor REQUIRE_EVENT_STREAM = chain -> {
        Response response = chain.proceed(chain.request());
        if (response.isSuccessful()) {
            String contentType = response.header("Content-Type");
            if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("text/event-stream")) {
                response.close();
                throw new UnexpectedContentTypeException(contentType);
            }
        }
        return response;
    };

    /** Whether a failure, or anything in its cause chain, is the content-type check's. */
    static boolean isUnexpectedContentType(Throwable t) {
        return find(t) != null;
    }

    /** The content-type check's message, for logs. */
    static String message(Throwable t) {
        UnexpectedContentTypeException e = find(t);
        return e == null ? String.valueOf(t) : e.getMessage();
    }

    private static UnexpectedContentTypeException find(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause() == c ? null : c.getCause()) {
            if (c instanceof UnexpectedContentTypeException) {
                return (UnexpectedContentTypeException) c;
            }
        }
        return null;
    }
}
