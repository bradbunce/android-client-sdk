package com.launchdarkly.sdk.android;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.android.DataModel.Flag;
import com.launchdarkly.sdk.android.subsystems.FDv2SourceResult;
import com.launchdarkly.sdk.android.subsystems.Synchronizer;
import com.launchdarkly.sdk.internal.events.DiagnosticStore;
import com.launchdarkly.sdk.internal.http.HttpProperties;

import java.net.URI;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;

/**
 * FDv2 streaming synchronizer: java-client-core's {@code FDv2StreamingSynchronizer} with Android's flags and
 * failure types, as Android's {@link Synchronizer}.
 * <p>
 * Maintains a long-lived SSE connection. If an optional {@link FDv2Requestor} is supplied, {@code ping} SSE
 * events are handled by issuing a poll request. If no requestor is supplied, {@code ping} events are ignored.
 */
final class FDv2StreamingSynchronizer implements Synchronizer, CoreBacked.CoreSynchronizer {
    /**
     * The time a stream must stay healthy, from its first valid result, to meet the reset threshold.
     */
    static final long RESET_THRESHOLD_MILLIS =
            com.launchdarkly.sdk.clientcore.FDv2StreamingSynchronizer.RESET_THRESHOLD_MILLIS;

    private final com.launchdarkly.sdk.clientcore.FDv2StreamingSynchronizer<Flag> core;

    /**
     * @param evaluationContext            the context to evaluate flags for
     * @param selectorSource               source of the current selector, sent as the request basis
     * @param streamBaseUri                base URI for the stream endpoint
     * @param streamRequestPath            path appended to the base URI for the stream request
     * @param requestor                    optional requestor for handling ping events via poll; may be null
     * @param initialReconnectDelayMillis  delay before reconnecting after an error, in milliseconds
     * @param resetThresholdMillis         time a stream must stay healthy to meet the reset threshold, in
     *                                     milliseconds
     * @param evaluationReasons            true to request evaluation reasons in the stream
     * @param usePost                      true to send the context in the request body via HTTP POST
     * @param httpProperties               HTTP configuration for the stream request
     * @param executor                     executor used to run the streaming loop on a background
     *                                     thread; should use background-priority threads
     * @param scheduler                    scheduler for the reset threshold timer
     * @param logger                       logger
     * @param diagnosticStore              optional store for stream diagnostics; may be null
     */
    FDv2StreamingSynchronizer(
            @NonNull LDContext evaluationContext,
            @NonNull SelectorSource selectorSource,
            @NonNull URI streamBaseUri,
            @NonNull String streamRequestPath,
            @Nullable FDv2Requestor requestor,
            int initialReconnectDelayMillis,
            long resetThresholdMillis,
            boolean evaluationReasons,
            boolean usePost,
            @NonNull HttpProperties httpProperties,
            @NonNull Executor executor,
            @NonNull ScheduledExecutorService scheduler,
            @NonNull LDLogger logger,
            @Nullable DiagnosticStore diagnosticStore
    ) {
        this.core = new com.launchdarkly.sdk.clientcore.FDv2StreamingSynchronizer<>(evaluationContext,
                selectorSource, streamBaseUri, streamRequestPath, requestor, initialReconnectDelayMillis,
                resetThresholdMillis, evaluationReasons, usePost, httpProperties, executor, scheduler,
                AndroidFlagCodec.INSTANCE, AndroidSourceFailures.INSTANCE, logger, diagnosticStore);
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
    public com.launchdarkly.sdk.clientcore.FDv2StreamingSynchronizer<Flag> core() {
        return core;
    }

    @Override
    @NonNull
    public String name() {
        return core.name();
    }
}
