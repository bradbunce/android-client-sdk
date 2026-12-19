package com.launchdarkly.sdk.clientcore;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Combining {@link AwaitFuture}s without a thread waiting on them. Internal: not part of either SDK's public
 * API.
 */
public final class CoreFutures {
    private CoreFutures() {}

    /**
     * Created on first use, so the pool exists only when {@link #fromFuture} bridges a pending future of
     * another kind, as an application's own source may return.
     */
    private static volatile ExecutorService bridgeExecutor;

    private static ExecutorService getBridgeExecutor() {
        ExecutorService e = bridgeExecutor;
        if (e == null) {
            synchronized (CoreFutures.class) {
                e = bridgeExecutor;
                if (e == null) {
                    e = Executors.newCachedThreadPool(r -> {
                        Thread t = new Thread(r, "LaunchDarkly-FutureBridge");
                        t.setDaemon(true);
                        return t;
                    });
                    bridgeExecutor = e;
                }
            }
        }
        return e;
    }

    /**
     * An {@link AwaitFuture} that completes as the given future does. An {@link AwaitFuture} is returned
     * as it is, and a future already done is read at once. Any other future is waited on by a pooled daemon
     * thread until it completes.
     */
    public static <T> AwaitFuture<T> fromFuture(final Future<T> future) {
        if (future instanceof AwaitFuture) {
            return (AwaitFuture<T>) future;
        }
        final AwaitFuture<T> result = new AwaitFuture<>();
        if (future.isDone()) {
            copy(future, result);
            return result;
        }
        getBridgeExecutor().execute(() -> copy(future, result));
        return result;
    }

    private static <T> void copy(Future<T> from, AwaitFuture<T> to) {
        try {
            to.set(from.get());
        } catch (Throwable t) {
            to.setException(t instanceof ExecutionException && t.getCause() != null ? t.getCause() : t);
        }
    }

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
