package com.launchdarkly.sdk.clientcore;

/**
 * Receives the outcome of an asynchronous operation. Exactly one method is called. Internal: not part of
 * either SDK's public API.
 *
 * @param <T> the result type
 */
public interface ResultCallback<T> {
    void onSuccess(T result);

    void onError(Throwable error);
}
