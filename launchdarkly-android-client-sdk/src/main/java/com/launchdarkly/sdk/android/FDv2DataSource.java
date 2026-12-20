package com.launchdarkly.sdk.android;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.android.DataModel.Flag;
import com.launchdarkly.sdk.android.subsystems.Callback;
import com.launchdarkly.sdk.android.subsystems.DataSource;
import com.launchdarkly.sdk.android.subsystems.DataSourceState;
import com.launchdarkly.sdk.android.subsystems.DataSourceUpdateSinkV2;
import com.launchdarkly.sdk.android.subsystems.Initializer;
import com.launchdarkly.sdk.android.subsystems.InitializerFromCache;
import com.launchdarkly.sdk.android.subsystems.Synchronizer;
import com.launchdarkly.sdk.clientcore.FDv2DataSourceSink;
import com.launchdarkly.sdk.clientcore.ResultCallback;
import com.launchdarkly.sdk.clientcore.SourceFactory;
import com.launchdarkly.sdk.fdv2.ChangeSet;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * FDv2 data source that runs initializers then synchronizers, applying change sets
 * via {@link DataSourceUpdateSinkV2}. Supports fallback (after INTERRUPTED timeout,
 * switch to next synchronizer) and recovery (when on non-prime synchronizer, try
 * to return to the first after timeout).
 * <p>
 * java-client-core's {@code FDv2DataSource} with Android's flags, sources, sink and failure types, as
 * Android's {@link DataSource}. Leading initializers marked {@link InitializerFromCache} run on the caller's
 * thread in {@link #start}.
 */
final class FDv2DataSource implements DataSource {

    /**
     * Factory for creating Initializer or Synchronizer instances.
     */
    public interface DataSourceFactory<T> {
        T build();
    }

    private final LDContext evaluationContext;
    private final com.launchdarkly.sdk.clientcore.FDv2DataSource<Flag> core;

    /**
     * Convenience constructor using default timeouts and delays.
     * See {@link #FDv2DataSource(LDContext, List, List, DataSourceFactory, DataSourceUpdateSinkV2,
     * ScheduledExecutorService, LDLogger, long, long, long, long, long, long)} for parameter documentation.
     */
    FDv2DataSource(
            @NonNull LDContext evaluationContext,
            @NonNull List<DataSourceFactory<Initializer>> initializers,
            @NonNull List<DataSourceFactory<Synchronizer>> synchronizers,
            @Nullable DataSourceFactory<Synchronizer> fdv1FallbackSynchronizer,
            @NonNull DataSourceUpdateSinkV2 dataSourceUpdateSink,
            @NonNull ScheduledExecutorService sharedExecutor,
            @NonNull LDLogger logger
    ) {
        this(evaluationContext, initializers, synchronizers, fdv1FallbackSynchronizer,
                dataSourceUpdateSink, sharedExecutor, logger,
                com.launchdarkly.sdk.clientcore.FDv2DataSource.DEFAULT_FALLBACK_TIMEOUT_MILLIS,
                com.launchdarkly.sdk.clientcore.FDv2DataSource.DEFAULT_RECOVERY_TIMEOUT_MILLIS,
                com.launchdarkly.sdk.clientcore.FDv2DataSource.DEFAULT_PARK_INITIAL_DELAY_MILLIS,
                com.launchdarkly.sdk.clientcore.FDv2DataSource.DEFAULT_PARK_MAX_DELAY_MILLIS,
                com.launchdarkly.sdk.clientcore.FDv2DataSource.DEFAULT_FAILOVER_DELAY_MILLIS,
                com.launchdarkly.sdk.clientcore.FDv2DataSource.DEFAULT_FDV1_FALLBACK_TTL_MILLIS);
    }

    /**
     * @param evaluationContext          the context to evaluate flags for
     * @param initializers               factories for one-shot initializers, tried in order; leading ones
     *                                   marked {@link InitializerFromCache} run during {@link #start}
     * @param synchronizers              factories for recurring synchronizers, tried in order
     * @param fdv1FallbackSynchronizer   factory for the FDv1 fallback synchronizer, or null if none;
     *                                   appended after the regular synchronizers in a blocked state
     *                                   and only activated when the server sends the
     *                                   {@code x-ld-fd-fallback} header
     * @param dataSourceUpdateSink       sink to apply changesets and status updates to
     * @param sharedExecutor             executor used for internal background tasks; must have at least
     *                                   2 threads available for this data source to run properly.
     * @param logger                     logger
     * @param fallbackTimeoutMillis      milliseconds of INTERRUPTED state before falling back to the
     *                                   next synchronizer
     * @param recoveryTimeoutMillis      milliseconds before attempting to recover to the primary
     *                                   synchronizer
     * @param parkInitialDelayMillis     base of the park delay, in milliseconds
     * @param parkMaxDelayMillis         maximum of the park delay, in milliseconds
     * @param failoverDelayMillis        base of the failover delay, in milliseconds
     * @param defaultFDv1FallbackTtlMillis duration of a fallback to FDv1, in milliseconds
     */
    FDv2DataSource(
            @NonNull LDContext evaluationContext,
            @NonNull List<DataSourceFactory<Initializer>> initializers,
            @NonNull List<DataSourceFactory<Synchronizer>> synchronizers,
            @Nullable DataSourceFactory<Synchronizer> fdv1FallbackSynchronizer,
            @NonNull DataSourceUpdateSinkV2 dataSourceUpdateSink,
            @NonNull ScheduledExecutorService sharedExecutor,
            @NonNull LDLogger logger,
            long fallbackTimeoutMillis,
            long recoveryTimeoutMillis,
            long parkInitialDelayMillis,
            long parkMaxDelayMillis,
            long failoverDelayMillis,
            long defaultFDv1FallbackTtlMillis
    ) {
        this(evaluationContext, initializers, synchronizers, fdv1FallbackSynchronizer, dataSourceUpdateSink,
                sharedExecutor, logger, fallbackTimeoutMillis, recoveryTimeoutMillis, parkInitialDelayMillis,
                parkMaxDelayMillis, failoverDelayMillis, defaultFDv1FallbackTtlMillis, null);
    }

    /**
     * Like the other constructors, with the selector of the data the SDK holds, so that a delta or an up-to-date
     * response with no basis is not applied (DATASYSTEM 1.1.8, 1.2.11).
     *
     * @param selectorSource the SDK's current selector, or null to accept every delta, as if a basis were held
     */
    FDv2DataSource(
            @NonNull LDContext evaluationContext,
            @NonNull List<DataSourceFactory<Initializer>> initializers,
            @NonNull List<DataSourceFactory<Synchronizer>> synchronizers,
            @Nullable DataSourceFactory<Synchronizer> fdv1FallbackSynchronizer,
            @NonNull DataSourceUpdateSinkV2 dataSourceUpdateSink,
            @NonNull ScheduledExecutorService sharedExecutor,
            @NonNull LDLogger logger,
            long fallbackTimeoutMillis,
            long recoveryTimeoutMillis,
            long parkInitialDelayMillis,
            long parkMaxDelayMillis,
            long failoverDelayMillis,
            long defaultFDv1FallbackTtlMillis,
            @Nullable com.launchdarkly.sdk.clientcore.SelectorSource selectorSource
    ) {
        this.evaluationContext = evaluationContext;

        // The leading initializers that load from the cache run before start returns.
        int startOfGeneralInitializers = 0;
        while (startOfGeneralInitializers < initializers.size()
                && initializers.get(startOfGeneralInitializers) instanceof InitializerFromCache) {
            startOfGeneralInitializers++;
        }
        List<SourceFactory<com.launchdarkly.sdk.clientcore.Initializer<Flag>>> cacheInitializers = new ArrayList<>();
        List<SourceFactory<com.launchdarkly.sdk.clientcore.Initializer<Flag>>> generalInitializers = new ArrayList<>();
        for (int i = 0; i < initializers.size(); i++) {
            (i < startOfGeneralInitializers ? cacheInitializers : generalInitializers)
                    .add(coreInitializer(initializers.get(i)));
        }
        List<SourceFactory<com.launchdarkly.sdk.clientcore.Synchronizer<Flag>>> coreSynchronizers = new ArrayList<>();
        for (DataSourceFactory<Synchronizer> factory : synchronizers) {
            coreSynchronizers.add(coreSynchronizer(factory));
        }

        this.core = new com.launchdarkly.sdk.clientcore.FDv2DataSource<>(evaluationContext,
                cacheInitializers, generalInitializers, coreSynchronizers,
                fdv1FallbackSynchronizer == null ? null : coreSynchronizer(fdv1FallbackSynchronizer),
                new Sink(dataSourceUpdateSink), sharedExecutor, AndroidSourceFailures.INSTANCE, logger,
                fallbackTimeoutMillis,
                com.launchdarkly.sdk.clientcore.FDv2DataSource.DEFAULT_FALLBACK_NOT_VALID_MILLIS,
                recoveryTimeoutMillis, parkInitialDelayMillis, parkMaxDelayMillis,
                failoverDelayMillis, defaultFDv1FallbackTtlMillis, selectorSource);
    }

    private static SourceFactory<com.launchdarkly.sdk.clientcore.Initializer<Flag>> coreInitializer(
            final DataSourceFactory<Initializer> factory) {
        return () -> {
            Initializer initializer = factory.build();
            return initializer == null ? null : FDv2Results.toCore(initializer);
        };
    }

    private static SourceFactory<com.launchdarkly.sdk.clientcore.Synchronizer<Flag>> coreSynchronizer(
            final DataSourceFactory<Synchronizer> factory) {
        return () -> {
            Synchronizer synchronizer = factory.build();
            return synchronizer == null ? null : FDv2Results.toCore(synchronizer);
        };
    }

    @Override
    public void start(@NonNull Callback<Boolean> resultCallback) {
        core.start(callback(resultCallback));
    }

    @Override
    public void stop(@NonNull Callback<Void> completionCallback) {
        core.stop(callback(completionCallback));
    }

    @Override
    public boolean needsRefresh(boolean newInBackground, @NonNull LDContext newEvaluationContext) {
        // FDv2 background/foreground transitions are handled externally by ConnectivityManager
        // via teardown/rebuild, so only request a rebuild when the evaluation context changes.
        return !evaluationContext.equals(newEvaluationContext);
    }

    private static <T> ResultCallback<T> callback(final Callback<T> callback) {
        return new ResultCallback<T>() {
            @Override
            public void onSuccess(T result) {
                callback.onSuccess(result);
            }

            @Override
            public void onError(Throwable error) {
                callback.onError(error);
            }
        };
    }

    /** Android's sink, as core's. */
    private static final class Sink implements FDv2DataSourceSink<Flag> {
        private final DataSourceUpdateSinkV2 sink;

        Sink(DataSourceUpdateSinkV2 sink) {
            this.sink = sink;
        }

        @Override
        public void apply(LDContext context, ChangeSet<Map<String, Flag>> changeSet) {
            sink.apply(context, changeSet);
        }

        @Override
        public void setStatus(State state, Throwable failure) {
            sink.setStatus(toAndroid(state), failure);
        }

        private static DataSourceState toAndroid(State state) {
            switch (state) {
                case VALID:
                    return DataSourceState.VALID;
                case INTERRUPTED:
                    return DataSourceState.INTERRUPTED;
                default:
                    return DataSourceState.OFF;
            }
        }
    }
}
