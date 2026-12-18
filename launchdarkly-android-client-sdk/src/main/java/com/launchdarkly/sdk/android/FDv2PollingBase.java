package com.launchdarkly.sdk.android;

import androidx.annotation.NonNull;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.android.subsystems.FDv2SourceResult;
import com.launchdarkly.sdk.clientcore.FDv2Polling;
import com.launchdarkly.sdk.fdv2.Selector;

/**
 * One FDv2 poll, mapped to Android's {@link FDv2SourceResult}: java-client-core's {@link FDv2Polling} with
 * Android's flags and failure types. {@link FDv2StreamingSynchronizer} uses it to answer a {@code ping}.
 */
abstract class FDv2PollingBase {
    private FDv2PollingBase() {}

    /**
     * As {@link FDv2Polling#doPoll}.
     *
     * @param oneShot true for an initializer, whose errors are all TERMINAL_ERROR so the orchestrator does
     *                not retry it
     */
    static FDv2SourceResult doPoll(
            @NonNull FDv2Requestor requestor,
            @NonNull LDLogger logger,
            @NonNull Selector selector,
            boolean oneShot) {
        return FDv2Results.toAndroid(FDv2Polling.doPoll(requestor, AndroidFlagCodec.INSTANCE,
                AndroidSourceFailures.INSTANCE, logger, selector, oneShot));
    }
}
