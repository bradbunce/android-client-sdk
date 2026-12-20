package com.launchdarkly.sdk.clientcore;

import com.launchdarkly.logging.LDLogger;

import java.io.IOException;
import java.util.concurrent.Executor;

/**
 * FDv2 polling initializer: issues a single poll request and returns the result. Internal: not part of either
 * SDK's public API.
 * <p>
 * Every HTTP error maps to TERMINAL_ERROR, so the orchestrator does not retry this initializer. A change set
 * with a non-empty selector completes initialization; an empty one moves on to the next initializer.
 * {@link #close()} abandons a poll in flight and completes the future with SHUTDOWN.
 *
 * @param <F> the SDK's flag type
 */
public class FDv2PollingInitializer<F> implements Initializer<F> {
    private final FDv2Requestor requestor;
    private final SelectorSource selectorSource;
    private final Executor executor;
    private final FlagCodec<F> codec;
    private final SourceFailures failures;
    private final LDLogger logger;
    private final AwaitFuture<SourceResult<F>> shutdownFuture = new AwaitFuture<>();
    private final PollTimes.ForContext pollTime;

    /**
     * @param executor runs the poll on a background thread
     */
    public FDv2PollingInitializer(FDv2Requestor requestor, SelectorSource selectorSource, Executor executor,
                                  FlagCodec<F> codec, SourceFailures failures, LDLogger logger) {
        this(requestor, selectorSource, executor, codec, failures, logger, null);
    }

    /**
     * Like the other constructor, recording its poll, so that a polling synchronizer started after it waits one
     * poll interval before its first poll (CONNMODE 3.1.1).
     *
     * @param pollTime the context's poll time, shared with the SDK's other polling sources; or null
     */
    public FDv2PollingInitializer(FDv2Requestor requestor, SelectorSource selectorSource, Executor executor,
                                  FlagCodec<F> codec, SourceFailures failures, LDLogger logger,
                                  PollTimes.ForContext pollTime) {
        this.pollTime = pollTime;
        this.requestor = requestor;
        this.selectorSource = selectorSource;
        this.executor = executor;
        this.codec = codec;
        this.failures = failures;
        this.logger = logger;
    }

    @Override
    public AwaitFuture<SourceResult<F>> run() {
        final AwaitFuture<SourceResult<F>> pollFuture = new AwaitFuture<>();
        executor.execute(() -> {
            try {
                if (pollTime != null) {
                    pollTime.record(System.currentTimeMillis());
                }
                pollFuture.set(FDv2Polling.doPoll(requestor, codec, failures, logger,
                        selectorSource.getSelector(), true));
            } catch (RuntimeException e) {
                LogHelpers.logExceptionAtErrorLevel(logger, e, "Unexpected exception in polling initializer");
                pollFuture.set(SourceResult.<F>status(SourceResult.Status.terminalError(e), false));
            }
        });
        return CoreFutures.anyOf(shutdownFuture, pollFuture);
    }

    @Override
    public void close() {
        shutdownFuture.set(SourceResult.<F>status(SourceResult.Status.shutdown(), false));
        try {
            requestor.close();
        } catch (IOException ignored) {
        }
    }

    @Override
    public String name() {
        return "PollingInitializer(V2)";
    }
}
