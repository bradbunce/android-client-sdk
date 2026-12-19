package com.launchdarkly.sdk.android;

import androidx.annotation.NonNull;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.android.DataModel.Flag;
import com.launchdarkly.sdk.android.subsystems.FDv2SourceResult;
import com.launchdarkly.sdk.android.subsystems.Synchronizer;
import com.launchdarkly.sdk.clientcore.FDv1Fetcher;

import java.io.IOException;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;

/**
 * FDv1 polling synchronizer used as a fallback when the server signals that FDv2 endpoints
 * are unavailable via the {@code x-ld-fd-fallback} response header.
 * <p>
 * java-client-core's {@code FDv1PollingSynchronizer} with Android's flags and failure types, as Android's
 * {@link Synchronizer}. It fetches through a {@link FeatureFetcher} (the same transport used by the
 * production FDv1 polling data source) and delivers each response as a full change set.
 */
final class FDv1PollingSynchronizer implements Synchronizer, CoreBacked.CoreSynchronizer {
    private final com.launchdarkly.sdk.clientcore.FDv1PollingSynchronizer<Flag> core;

    /**
     * @param evaluationContext  the context to evaluate flags for
     * @param fetcher            the HTTP transport for FDv1 polling requests
     * @param executor           scheduler for recurring poll tasks
     * @param initialDelayMillis delay before the first poll in milliseconds
     * @param pollIntervalMillis delay between the end of one poll and the start of the next
     * @param logger             logger
     */
    FDv1PollingSynchronizer(
            @NonNull LDContext evaluationContext,
            @NonNull FeatureFetcher fetcher,
            @NonNull ScheduledExecutorService executor,
            long initialDelayMillis,
            long pollIntervalMillis,
            @NonNull LDLogger logger) {
        this.core = new com.launchdarkly.sdk.clientcore.FDv1PollingSynchronizer<>(
                new ContextFetcher(evaluationContext, fetcher), executor, initialDelayMillis,
                pollIntervalMillis, AndroidFlagCodec.INSTANCE, AndroidSourceFailures.INSTANCE, logger);
    }

    @Override
    @NonNull
    public Future<FDv2SourceResult> next() {
        return FDv2Results.map(core.next(), FDv2Results::toAndroid);
    }

    @Override
    public void close() {
        core.close();
    }

    @Override
    public com.launchdarkly.sdk.clientcore.FDv1PollingSynchronizer<Flag> core() {
        return core;
    }

    @Override
    @NonNull
    public String name() {
        return core.name();
    }

    /** A {@link FeatureFetcher} bound to one context, as core's {@link FDv1Fetcher}. */
    private static final class ContextFetcher implements FDv1Fetcher {
        private final LDContext context;
        private final FeatureFetcher fetcher;

        ContextFetcher(LDContext context, FeatureFetcher fetcher) {
            this.context = context;
            this.fetcher = fetcher;
        }

        @Override
        public void fetch(final FDv1Fetcher.Callback callback) {
            fetcher.fetch(context, new com.launchdarkly.sdk.android.subsystems.Callback<String>() {
                @Override
                public void onSuccess(String json) {
                    callback.onSuccess(json);
                }

                @Override
                public void onError(Throwable error) {
                    callback.onError(error);
                }
            });
        }

        @Override
        public void close() throws IOException {
            fetcher.close();
        }
    }
}
