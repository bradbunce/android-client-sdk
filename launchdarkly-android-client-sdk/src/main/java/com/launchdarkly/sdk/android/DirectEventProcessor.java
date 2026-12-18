package com.launchdarkly.sdk.android;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.android.subsystems.EventProcessor;
import com.launchdarkly.sdk.clientcore.AnalyticsEventSender;
import com.launchdarkly.sdk.clientcore.DeliveryRetryState;
import com.launchdarkly.sdk.clientcore.EventStore;
import com.launchdarkly.sdk.clientcore.OutboundEventBuffer;
import com.launchdarkly.sdk.internal.events.DiagnosticStore;
import com.launchdarkly.sdk.internal.events.EventSender;

import java.net.URI;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;

/**
 * The Android SDK's event processor: the shared
 * {@link com.launchdarkly.sdk.clientcore.DirectEventProcessor} behind Android's {@link EventProcessor}
 * interface. Every method of that interface is implemented by the shared class.
 */
final class DirectEventProcessor extends com.launchdarkly.sdk.clientcore.DirectEventProcessor
        implements EventProcessor {
    DirectEventProcessor(
            OutboundEventBuffer eventBuffer,
            EventStore store,
            EventSender diagnosticEventSender,
            AnalyticsEventSender analyticsEventSender,
            DeliveryRetryState retryState,
            URI eventsUri,
            DiagnosticStore diagnosticStore,
            int capacity,
            boolean commitOnCallerThread,
            long flushIntervalMillis,
            long diagnosticRecordingIntervalMillis,
            long closeBudgetMillis,
            Pacing pacing,
            boolean initiallyInBackground,
            boolean initiallyOffline,
            ScheduledExecutorService scheduler,
            ExecutorService commitExecutor,
            ExecutorService diagnosticExecutor,
            LDLogger logger
    ) {
        super(eventBuffer, store, diagnosticEventSender, analyticsEventSender, retryState, eventsUri,
                diagnosticStore, capacity, commitOnCallerThread, flushIntervalMillis,
                diagnosticRecordingIntervalMillis, closeBudgetMillis, pacing, initiallyInBackground,
                initiallyOffline, scheduler, commitExecutor, diagnosticExecutor, logger);
    }
}
