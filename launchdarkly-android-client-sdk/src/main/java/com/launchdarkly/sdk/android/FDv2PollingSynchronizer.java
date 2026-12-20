package com.launchdarkly.sdk.android;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.android.DataModel.Flag;
import com.launchdarkly.sdk.android.subsystems.FDv2SourceResult;
import com.launchdarkly.sdk.android.subsystems.Synchronizer;
import com.launchdarkly.sdk.clientcore.PollTimes;

import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;

/**
 * FDv2 polling synchronizer: java-client-core's {@code FDv2PollingSynchronizer} with Android's flags and
 * failure types, as Android's {@link Synchronizer}. It polls at a fixed interval, after an optional initial
 * delay, and a TERMINAL_ERROR ends it.
 */
final class FDv2PollingSynchronizer implements Synchronizer, CoreBacked.CoreSynchronizer {
    private final com.launchdarkly.sdk.clientcore.FDv2PollingSynchronizer<Flag> core;

    /**
     * @param executor            scheduler for the polls; should use background-priority threads
     * @param initialDelayMillis  the wait before the first poll; 0 polls at once, and a non-zero value is
     *                            used when moving from streaming to background polling
     * @param pollIntervalMillis  the wait from the end of one poll to the start of the next
     */
    FDv2PollingSynchronizer(
            @NonNull FDv2Requestor requestor,
            @NonNull SelectorSource selectorSource,
            @NonNull ScheduledExecutorService executor,
            long initialDelayMillis,
            long pollIntervalMillis,
            @NonNull LDLogger logger) {
        this(requestor, selectorSource, executor, initialDelayMillis, pollIntervalMillis, logger, null);
    }

    /**
     * @param pollTime the context's poll time, shared with the SDK's other polling sources for rate limiting
     *                 (CONNMODE 3.1.1); or null for none
     */
    FDv2PollingSynchronizer(
            @NonNull FDv2Requestor requestor,
            @NonNull SelectorSource selectorSource,
            @NonNull ScheduledExecutorService executor,
            long initialDelayMillis,
            long pollIntervalMillis,
            @NonNull LDLogger logger,
            @Nullable PollTimes.ForContext pollTime) {
        this.core = new com.launchdarkly.sdk.clientcore.FDv2PollingSynchronizer<>(requestor, selectorSource,
                executor, initialDelayMillis, pollIntervalMillis, AndroidFlagCodec.INSTANCE,
                AndroidSourceFailures.INSTANCE, logger, pollTime);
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
    public com.launchdarkly.sdk.clientcore.FDv2PollingSynchronizer<Flag> core() {
        return core;
    }

    @Override
    @NonNull
    public String name() {
        return core.name();
    }
}
