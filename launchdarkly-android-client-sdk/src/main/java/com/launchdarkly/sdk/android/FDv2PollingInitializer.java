package com.launchdarkly.sdk.android;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.android.DataModel.Flag;
import com.launchdarkly.sdk.android.subsystems.FDv2SourceResult;
import com.launchdarkly.sdk.android.subsystems.Initializer;

import java.util.concurrent.Executor;
import java.util.concurrent.Future;

/**
 * FDv2 polling initializer: java-client-core's {@code FDv2PollingInitializer} with Android's flags and
 * failure types, as Android's {@link Initializer}. It polls once; every HTTP error is TERMINAL_ERROR, and
 * {@link #close()} completes the result with SHUTDOWN.
 */
final class FDv2PollingInitializer implements Initializer, CoreBacked.CoreInitializer {
    private final com.launchdarkly.sdk.clientcore.FDv2PollingInitializer<Flag> core;

    /**
     * @param executor runs the poll on a background thread; should use background-priority threads
     */
    FDv2PollingInitializer(
            @NonNull FDv2Requestor requestor,
            @NonNull SelectorSource selectorSource,
            @NonNull Executor executor,
            @NonNull LDLogger logger) {
        this(requestor, selectorSource, executor, logger, null);
    }

    /**
     * @param pollTime the context's poll time, shared with the SDK's other polling sources for rate limiting
     *                 (CONNMODE 3.1.1); or null for none
     */
    FDv2PollingInitializer(
            @NonNull FDv2Requestor requestor,
            @NonNull SelectorSource selectorSource,
            @NonNull Executor executor,
            @NonNull LDLogger logger,
            @Nullable com.launchdarkly.sdk.clientcore.PollTimes.ForContext pollTime) {
        this.core = new com.launchdarkly.sdk.clientcore.FDv2PollingInitializer<>(requestor, selectorSource,
                executor, AndroidFlagCodec.INSTANCE, AndroidSourceFailures.INSTANCE, logger, pollTime);
    }

    @Override
    @NonNull
    public Future<FDv2SourceResult> run() {
        return FDv2Results.map(core.run(), FDv2Results::toAndroid);
    }

    @Override
    public void close() {
        core.close();
    }

    @Override
    public com.launchdarkly.sdk.clientcore.FDv2PollingInitializer<Flag> core() {
        return core;
    }

    @Override
    @NonNull
    public String name() {
        return core.name();
    }
}
