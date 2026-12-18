package com.launchdarkly.sdk.clientcore;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * A future that is completed by calling {@link #set} or {@link #setException}, and that runs
 * listeners when it completes. Internal: not part of either SDK's public API.
 */
public class AwaitFuture<T> implements Future<T> {
    private volatile T result = null;
    private volatile Throwable error = null;
    private volatile boolean completed = false;
    private final Object lock = new Object();
    private List<Runnable> listeners = new ArrayList<>();

    public AwaitFuture() {}

    /** A future already completed with the given value. */
    public static <T> AwaitFuture<T> completed(T value) {
        AwaitFuture<T> future = new AwaitFuture<>();
        future.set(value);
        return future;
    }

    public void set(T value) {
        List<Runnable> toNotify = completeWith(value, null);
        runListeners(toNotify);
    }

    public void setException(Throwable error) {
        List<Runnable> toNotify = completeWith(null, error);
        runListeners(toNotify);
    }

    public void addListener(Runnable listener) {
        synchronized (lock) {
            if (!completed) {
                listeners.add(listener);
                return;
            }
        }
        listener.run();
    }

    /**
     * Removes a listener that was previously added. Used by anyOf to avoid accumulating
     * listeners on long-lived futures when the race is decided by another future.
     */
    public void removeListener(Runnable listener) {
        synchronized (lock) {
            if (listeners != null) {
                listeners.remove(listener);
            }
        }
    }

    /** For tests: returns current listener count so accumulation can be asserted. */
    public int getListenerCount() {
        synchronized (lock) {
            return listeners == null ? 0 : listeners.size();
        }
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
        return completed;
    }

    @Override
    public T get() throws ExecutionException, InterruptedException {
        synchronized (lock) {
            while (!completed) {
                lock.wait();
            }
        }
        if (error != null) {
            throw new ExecutionException(error);
        }
        return result;
    }

    @Override
    public T get(long timeout, TimeUnit unit) throws ExecutionException,
            TimeoutException, InterruptedException {
        long remaining = unit.toNanos(timeout);
        long doneAt = remaining + System.nanoTime();
        synchronized (lock) {
            while (!completed && remaining > 0) {
                TimeUnit.NANOSECONDS.timedWait(lock, remaining);
                remaining = doneAt - System.nanoTime();
            }
        }
        if (!completed) {
            throw new TimeoutException("LDAwaitFuture timed out awaiting completion");
        }
        if (error != null) {
            throw new ExecutionException(error);
        }
        return result;
    }

    private List<Runnable> completeWith(T value, Throwable err) {
        synchronized (lock) {
            if (completed) {
                return null;
            }
            this.result = value;
            this.error = err;
            this.completed = true;
            List<Runnable> toNotify = listeners;
            listeners = null;
            lock.notifyAll();
            return toNotify;
        }
    }

    private static void runListeners(List<Runnable> listeners) {
        if (listeners != null) {
            for (Runnable r : listeners) {
                r.run();
            }
        }
    }
}
