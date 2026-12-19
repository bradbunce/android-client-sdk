package com.launchdarkly.sdk.android;

import com.launchdarkly.sdk.android.DataModel.Flag;
import com.launchdarkly.sdk.android.subsystems.FDv2SourceResult;
import com.launchdarkly.sdk.clientcore.AwaitFuture;
import com.launchdarkly.sdk.clientcore.SourceResult;

import java.io.IOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Converts between Android's public FDv2 types and java-client-core's. A result's change set is passed
 * through, never copied.
 */
final class FDv2Results {
    private FDv2Results() {}

    static SourceResult<Flag> toCore(FDv2SourceResult result) {
        if (result == null) {
            return null;
        }
        FDv2SourceResult.Status s = result.getStatus();
        return SourceResult.of(result.getResultType(), result.getChangeSet(), s == null ? null : toCore(s),
                result.isFdv1Fallback(), result.isResetThresholdMet());
    }

    static FDv2SourceResult toAndroid(SourceResult<Flag> result) {
        if (result == null) {
            return null;
        }
        FDv2SourceResult converted = result.getStatus() != null
                ? FDv2SourceResult.status(toAndroid(result.getStatus()), result.isFdv1Fallback())
                : FDv2SourceResult.changeSet(result.getChangeSet(), result.isFdv1Fallback());
        return result.isResetThresholdMet() ? converted.withResetThresholdMet() : converted;
    }

    private static SourceResult.Status toCore(FDv2SourceResult.Status s) {
        switch (s.getState()) {
            case GOODBYE:
                return SourceResult.Status.goodbye(s.getReason());
            case INTERRUPTED:
                return SourceResult.Status.interrupted(s.getError());
            case TERMINAL_ERROR:
                return SourceResult.Status.terminalError(s.getError());
            default:
                return SourceResult.Status.shutdown();
        }
    }

    private static FDv2SourceResult.Status toAndroid(SourceResult.Status s) {
        switch (s.getState()) {
            case GOODBYE:
                return FDv2SourceResult.Status.goodbye(s.getReason());
            case INTERRUPTED:
                return FDv2SourceResult.Status.interrupted(s.getError());
            case TERMINAL_ERROR:
                return FDv2SourceResult.Status.terminalError(s.getError());
            default:
                return FDv2SourceResult.Status.shutdown();
        }
    }

    /** An application's or the SDK's Android synchronizer, as core sees it: an SDK source's own core one. */
    static com.launchdarkly.sdk.clientcore.Synchronizer<Flag> toCore(
            final com.launchdarkly.sdk.android.subsystems.Synchronizer synchronizer) {
        if (synchronizer instanceof CoreBacked.CoreSynchronizer) {
            return ((CoreBacked.CoreSynchronizer) synchronizer).core();
        }
        return new com.launchdarkly.sdk.clientcore.Synchronizer<Flag>() {
            @Override
            public Future<SourceResult<Flag>> next() {
                return map(synchronizer.next(), FDv2Results::toCore);
            }

            @Override
            public String name() {
                return synchronizer.name();
            }

            @Override
            public void close() throws IOException {
                synchronizer.close();
            }
        };
    }

    /** A core synchronizer, as Android's public type. */
    static com.launchdarkly.sdk.android.subsystems.Synchronizer toAndroid(
            final com.launchdarkly.sdk.clientcore.Synchronizer<Flag> synchronizer) {
        return new com.launchdarkly.sdk.android.subsystems.Synchronizer() {
            @Override
            public Future<FDv2SourceResult> next() {
                return map(synchronizer.next(), FDv2Results::toAndroid);
            }

            @Override
            public String name() {
                return synchronizer.name();
            }

            @Override
            public void close() throws IOException {
                synchronizer.close();
            }
        };
    }

    /** An application's or the SDK's Android initializer, as core sees it: an SDK source's own core one. */
    static com.launchdarkly.sdk.clientcore.Initializer<Flag> toCore(
            final com.launchdarkly.sdk.android.subsystems.Initializer initializer) {
        if (initializer instanceof CoreBacked.CoreInitializer) {
            return ((CoreBacked.CoreInitializer) initializer).core();
        }
        return new com.launchdarkly.sdk.clientcore.Initializer<Flag>() {
            @Override
            public Future<SourceResult<Flag>> run() {
                return map(initializer.run(), FDv2Results::toCore);
            }

            @Override
            public String name() {
                return initializer.name();
            }

            @Override
            public void close() throws IOException {
                initializer.close();
            }
        };
    }

    /** A core initializer, as Android's public type. */
    static com.launchdarkly.sdk.android.subsystems.Initializer toAndroid(
            final com.launchdarkly.sdk.clientcore.Initializer<Flag> initializer) {
        return new com.launchdarkly.sdk.android.subsystems.Initializer() {
            @Override
            public Future<FDv2SourceResult> run() {
                return map(initializer.run(), FDv2Results::toAndroid);
            }

            @Override
            public String name() {
                return initializer.name();
            }

            @Override
            public void close() throws IOException {
                initializer.close();
            }
        };
    }

    /**
     * A future converted as it completes. An {@link AwaitFuture} source, as every core and SDK source returns,
     * gives an {@link AwaitFuture} that its listener completes, so a caller racing it with others waits on no
     * thread. Any other future is converted when it is read.
     */
    static <A, B> Future<B> map(Future<A> source, final Conversion<A, B> conversion) {
        if (!(source instanceof AwaitFuture)) {
            return new Mapped<>(source, conversion);
        }
        final AwaitFuture<A> awaitable = (AwaitFuture<A>) source;
        final AwaitFuture<B> converted = new AwaitFuture<>();
        awaitable.addListener(() -> {
            try {
                converted.set(conversion.apply(awaitable.get()));
            } catch (Throwable t) {
                converted.setException(t instanceof ExecutionException && t.getCause() != null ? t.getCause() : t);
            }
        });
        return converted;
    }

    /** Android's API level 21 has no java.util.function. */
    interface Conversion<A, B> {
        B apply(A a);
    }

    /** A future whose value is converted when it is read; cancelling it cancels the source's. */
    static final class Mapped<A, B> implements Future<B> {
        private final Future<A> source;
        private final Conversion<A, B> conversion;

        Mapped(Future<A> source, Conversion<A, B> conversion) {
            this.source = source;
            this.conversion = conversion;
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            return source.cancel(mayInterruptIfRunning);
        }

        @Override
        public boolean isCancelled() {
            return source.isCancelled();
        }

        @Override
        public boolean isDone() {
            return source.isDone();
        }

        @Override
        public B get() throws InterruptedException, ExecutionException {
            return conversion.apply(source.get());
        }

        @Override
        public B get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException,
                TimeoutException {
            return conversion.apply(source.get(timeout, unit));
        }
    }
}
