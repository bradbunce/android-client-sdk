package com.launchdarkly.sdk.clientcore;

import java.util.LinkedList;

/**
 * A thread-safe queue whose consumers take items as futures. Internal: not part of either SDK's public API.
 * <p>
 * A {@link #take()} before an item is there gets a future that the next {@link #put} completes; one after
 * gets a future already done. Waiting consumers are served in the order they took.
 *
 * @param <T> the item type
 */
public final class AsyncQueue<T> {
    private final LinkedList<T> items = new LinkedList<>();
    private final LinkedList<AwaitFuture<T>> pendingFutures = new LinkedList<>();

    public void put(T item) {
        AwaitFuture<T> pendingFuture;
        synchronized (this) {
            pendingFuture = pendingFutures.pollFirst();
            if (pendingFuture == null) {
                items.addLast(item);
                return;
            }
        }
        pendingFuture.set(item);
    }

    public synchronized AwaitFuture<T> take() {
        if (!items.isEmpty()) {
            return AwaitFuture.completed(items.removeFirst());
        }
        AwaitFuture<T> future = new AwaitFuture<>();
        pendingFutures.addLast(future);
        return future;
    }
}
