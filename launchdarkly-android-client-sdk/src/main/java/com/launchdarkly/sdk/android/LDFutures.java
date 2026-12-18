package com.launchdarkly.sdk.android;

import androidx.annotation.NonNull;

import com.launchdarkly.sdk.clientcore.AwaitFuture;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Helpers for asynchronous results, including settable futures and anyOf for racing completions.
 * <p>
 * Use this when you need CompletableFuture-like behavior (e.g. anyOf) on all Android API levels.
 * {@link LDAwaitFuture} is a settable {@link Future}; {@link #anyOf(Future[])} returns when the
 * first of several futures completes.
 */
public final class LDFutures {
    private LDFutures() {}

    /**
     * Lazily initialized so the pool is only created when {@link #fromFuture} actually needs
     * to bridge a non-{@link LDAwaitFuture} that is not yet done. Call sites that only use
     * LDAwaitFuture (e.g. FDv2DataSource) never allocate this executor.
     */
    private static volatile ExecutorService bridgeExecutor;

    private static ExecutorService getBridgeExecutor() {
        ExecutorService e = bridgeExecutor;
        if (e == null) {
            synchronized (LDFutures.class) {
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
     * Converts any Future to an LDAwaitFuture that completes when the given future completes.
     * If the future is already an LDAwaitFuture, returns it as-is. A future of the shared core is
     * forwarded when it completes, also without a thread.
     * <p>
     * If the future is already done, it is resolved synchronously without spawning a thread.
     * Otherwise, a pooled daemon thread blocks on the future until it completes.
     *
     * @param future the future to wrap
     * @param <T>    result type
     * @return an LDAwaitFuture that completes with the same result or exception
     */
    public static <T> LDAwaitFuture<T> fromFuture(Future<T> future) {
        if (future instanceof LDAwaitFuture) {
            @SuppressWarnings("unchecked")
            LDAwaitFuture<T> already = (LDAwaitFuture<T>) future;
            return already;
        }
        if (future instanceof AwaitFuture) {
            // The shared core's own futures, such as the event processor's: forwarded when they
            // complete, so no thread waits on them.
            @SuppressWarnings("unchecked")
            AwaitFuture<T> source = (AwaitFuture<T>) future;
            LDAwaitFuture<T> forwarded = new LDAwaitFuture<>();
            source.addListener(() -> {
                try {
                    forwarded.set(source.get());
                } catch (Throwable t) {
                    forwarded.setException(t instanceof ExecutionException && t.getCause() != null ? t.getCause() : t);
                }
            });
            return forwarded;
        }
        LDAwaitFuture<T> result = new LDAwaitFuture<>();
        if (future.isDone()) {
            try {
                result.set(future.get());
            } catch (Throwable t) {
                result.setException(t instanceof ExecutionException && t.getCause() != null ? t.getCause() : t);
            }
            return result;
        }
        getBridgeExecutor().execute(() -> {
            try {
                result.set(future.get());
            } catch (Throwable t) {
                result.setException(t instanceof ExecutionException && t.getCause() != null ? t.getCause() : t);
            }
        });
        return result;
    }

    /**
     * Runs a blocking call on a pooled daemon thread and reports its result as a future.
     * <p>
     * Use this where a caller has a deadline but the work it is waiting for has no way to take one.
     * The call is left running if the caller stops waiting; nothing interrupts it.
     * <p>
     * This method is not stable, and not subject to any backwards compatibility guarantees or semantic versioning.
     * It is experimental.
     *
     * @param task the blocking call
     * @param <T>  result type
     * @return a future that completes with the call's result, or with whatever it threw
     */
    public static <T> Future<T> fromBlockingCall(Callable<T> task) {
        LDAwaitFuture<T> result = new LDAwaitFuture<>();
        getBridgeExecutor().execute(() -> {
            try {
                result.set(task.call());
            } catch (Throwable t) {
                result.setException(t);
            }
        });
        return result;
    }

    /**
     * Returns a future that completes when the first of the given futures completes.
     * Equivalent to CompletableFuture.anyOf. Works with any {@link Future} (API-level safe).
     *
     * @param futures the futures to race (null or empty returns a future that never completes)
     * @param <T>     common result type; use {@code Object} when mixing futures of different types
     * @return an {@link LDAwaitFuture} that completes with the first result (or the first exception)
     */
    @SafeVarargs
    @SuppressWarnings("unchecked")
    public static <T> LDAwaitFuture<T> anyOf(Future<? extends T>... futures) {
        if (futures == null || futures.length == 0) {
            return new LDAwaitFuture<>();
        }
        LDAwaitFuture<T> result = new LDAwaitFuture<>();
        AtomicBoolean won = new AtomicBoolean(false);
        LDAwaitFuture<?>[] awaitables = new LDAwaitFuture<?>[futures.length];
        Runnable[] listeners = new Runnable[futures.length];
        for (int i = 0; i < futures.length; i++) {
            Future<?> f = futures[i];
            LDAwaitFuture<?> awaitable = f instanceof LDAwaitFuture ? (LDAwaitFuture<?>) f : fromFuture(f);
            awaitables[i] = awaitable;
            Runnable listener = () -> {
                if (won.compareAndSet(false, true)) {
                    try {
                        result.set((T) awaitable.get());
                    } catch (Throwable t) {
                        result.setException(t instanceof ExecutionException && t.getCause() != null ? t.getCause() : t);
                    }
                    // Remove this listener from all futures so long-lived ones (e.g. conditions)
                    // don't accumulate listeners when another future wins each iteration.
                    for (int j = 0; j < awaitables.length; j++) {
                        awaitables[j].removeListener(listeners[j]);
                    }
                }
            };
            listeners[i] = listener;
        }
        for (int i = 0; i < futures.length; i++) {
            awaitables[i].addListener(listeners[i]);
        }
        // If the first (or any) future was already completed, its listener ran synchronously
        // during addListener above and removed only listeners already registered. Any listener
        // added later was never removed — remove them now to avoid a leak on long-lived futures.
        if (result.isDone()) {
            for (int i = 0; i < awaitables.length; i++) {
                awaitables[i].removeListener(listeners[i]);
            }
        }
        return result;
    }
}

class LDSuccessFuture<T> implements Future<T> {
    private final T result;

    LDSuccessFuture(T result) {
        this.result = result;
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
        return false;
    }

    @Override
    public boolean isCancelled() {
        return false;
    }

    @Override
    public boolean isDone() {
        return true;
    }

    @Override
    public T get() {
        return result;
    }

    @Override
    public T get(long timeout, @NonNull TimeUnit unit) {
        return result;
    }
}

class LDFailedFuture<T> implements Future<T> {
    private final Throwable error;

    LDFailedFuture(Throwable error) {
        this.error = error;
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
        return false;
    }

    @Override
    public boolean isCancelled() {
        return false;
    }

    @Override
    public boolean isDone() {
        return true;
    }

    @Override
    public T get() throws ExecutionException {
        throw new ExecutionException(error);
    }

    @Override
    public T get(long timeout, @NonNull TimeUnit unit) throws ExecutionException {
        throw new ExecutionException(error);
    }
}

/**
 * The Android SDK's name for {@link AwaitFuture}, which now lives in the shared core module.
 */
class LDAwaitFuture<T> extends AwaitFuture<T> {
    LDAwaitFuture() {}
}

/**
 * A thread-safe, non-blocking async queue where producers put items and consumers take items
 * as futures. Analogous to {@code IterableAsyncQueue} in java-core internal.
 * <p>
 * If a consumer calls {@link #take()} before an item is available, it receives a pending
 * {@link LDAwaitFuture} that is completed when the next {@link #put(Object)} call arrives.
 * If an item was already put before take() is called, the returned future is already done.
 * <p>
 * Multiple concurrent consumers are supported; pending futures are satisfied in FIFO order.
 *
 * @param <T> the item type
 */
class LDAsyncQueue<T> {
    private final java.util.LinkedList<T> items = new java.util.LinkedList<>();
    private final java.util.LinkedList<LDAwaitFuture<T>> pendingFutures = new java.util.LinkedList<>();

    /**
     * Enqueues an item. If a consumer is waiting in {@link #take()}, the oldest pending future
     * is completed immediately with this item; otherwise the item is buffered.
     */
    void put(T item) {
        LDAwaitFuture<T> pendingFuture = null;
        synchronized (this) {
            LDAwaitFuture<T> next = pendingFutures.pollFirst();
            if (next != null) {
                pendingFuture = next;
            } else {
                items.addLast(item);
                return;
            }
        }
        pendingFuture.set(item);
    }

    /**
     * Returns a future that completes with the next available item. If an item is already
     * buffered, the returned future is immediately done. Otherwise the future will complete
     * when the next {@link #put(Object)} call arrives.
     */
    synchronized java.util.concurrent.Future<T> take() {
        if (!items.isEmpty()) {
            LDAwaitFuture<T> result = new LDAwaitFuture<>();
            result.set(items.removeFirst());
            return result;
        }
        LDAwaitFuture<T> future = new LDAwaitFuture<>();
        pendingFutures.addLast(future);
        return future;
    }
}
