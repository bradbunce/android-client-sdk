package com.launchdarkly.sdk.clientcore;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Combining {@link AwaitFuture}s without a thread waiting on them. Internal: not part of either SDK's public
 * API.
 */
public final class CoreFutures {
    private CoreFutures() {}

    /**
     * A future that completes with whichever of these completes first. Once one has, the listeners on the
     * others are removed, so a long-lived future raced again and again does not collect them.
     */
    @SafeVarargs
    public static <T> AwaitFuture<T> anyOf(final AwaitFuture<? extends T>... futures) {
        final AwaitFuture<T> result = new AwaitFuture<>();
        if (futures == null || futures.length == 0) {
            return result;
        }
        final AtomicBoolean won = new AtomicBoolean(false);
        final Runnable[] listeners = new Runnable[futures.length];
        for (int i = 0; i < futures.length; i++) {
            final AwaitFuture<? extends T> f = futures[i];
            listeners[i] = () -> {
                if (won.compareAndSet(false, true)) {
                    try {
                        result.set(f.get());
                    } catch (Throwable t) {
                        result.setException(t instanceof ExecutionException && t.getCause() != null
                                ? t.getCause() : t);
                    }
                    for (int j = 0; j < futures.length; j++) {
                        if (listeners[j] != null) {
                            futures[j].removeListener(listeners[j]);
                        }
                    }
                }
            };
        }
        for (int i = 0; i < futures.length; i++) {
            futures[i].addListener(listeners[i]);
        }
        // A future already complete ran its listener inside addListener, before the later ones were added.
        if (result.isDone()) {
            for (int i = 0; i < futures.length; i++) {
                futures[i].removeListener(listeners[i]);
            }
        }
        return result;
    }
}
