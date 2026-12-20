package com.launchdarkly.sdk.clientcore;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.fdv2.SourceResultType;
import com.launchdarkly.sdk.fdv2.SourceSignal;

import java.io.IOException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * FDv2 polling synchronizer: polls at a fixed interval and delivers each result through {@link #next()}.
 * Internal: not part of either SDK's public API.
 * <p>
 * An initial delay can defer the first poll, as when moving from streaming to background polling. Results go
 * into an {@link AsyncQueue}, and {@link #next()} races it against a shutdown future so that {@link #close()}
 * always answers a waiting caller. A TERMINAL_ERROR cancels the schedule and completes the shutdown future,
 * so every later {@link #next()} returns it at once.
 *
 * @param <F> the SDK's flag type
 */
public class FDv2PollingSynchronizer<F> implements Synchronizer<F> {
    /** The number of consecutive successful polls that meets the reset threshold. */
    private static final int RESET_THRESHOLD_SUCCESSFUL_POLLS = 2;

    private final FDv2Requestor requestor;
    private final SelectorSource selectorSource;
    private final FlagCodec<F> codec;
    private final SourceFailures failures;
    private final LDLogger logger;
    private final AsyncQueue<SourceResult<F>> resultQueue = new AsyncQueue<>();
    private final AwaitFuture<SourceResult<F>> shutdownFuture = new AwaitFuture<>();
    private final ScheduledExecutorService executor;
    private final long pollIntervalMillis;
    private final PollTimes.ForContext pollTime;
    private volatile ScheduledFuture<?> scheduledTask;
    private final Object taskLock = new Object();

    /**
     * Only {@link #pollAndEnqueue()} reads or writes this. Each poll schedules the next, so runs never
     * overlap.
     */
    private int consecutiveSuccessfulPolls = 0;

    /**
     * @param executor           schedules the polls, on background threads
     * @param initialDelayMillis the wait before the first poll; 0 polls at once
     * @param pollIntervalMillis the wait from the end of one poll to the start of the next
     */
    public FDv2PollingSynchronizer(FDv2Requestor requestor, SelectorSource selectorSource,
                                   ScheduledExecutorService executor, long initialDelayMillis,
                                   long pollIntervalMillis, FlagCodec<F> codec, SourceFailures failures,
                                   LDLogger logger) {
        this(requestor, selectorSource, executor, initialDelayMillis, pollIntervalMillis, codec, failures, logger,
                null);
    }

    /**
     * Like the other constructor, with rate limiting (CONNMODE 3.1.1): the first poll also waits until one poll
     * interval has passed since the last poll for this context, by any source.
     *
     * @param pollTime the context's poll time, shared with the SDK's other polling sources; or null for no rate
     *                 limiting
     */
    public FDv2PollingSynchronizer(FDv2Requestor requestor, SelectorSource selectorSource,
                                   ScheduledExecutorService executor, long initialDelayMillis,
                                   long pollIntervalMillis, FlagCodec<F> codec, SourceFailures failures,
                                   LDLogger logger, PollTimes.ForContext pollTime) {
        this.requestor = requestor;
        this.selectorSource = selectorSource;
        this.codec = codec;
        this.failures = failures;
        this.logger = logger;
        this.executor = executor;
        this.pollIntervalMillis = pollIntervalMillis;
        this.pollTime = pollTime;
        long firstDelayMillis = initialDelayMillis;
        if (pollTime != null) {
            long rateLimitMillis = pollTime.delayBeforePollMillis(pollIntervalMillis, System.currentTimeMillis());
            if (rateLimitMillis > firstDelayMillis) {
                logger.debug("Polled this context recently; the first poll waits {} ms", rateLimitMillis);
                firstDelayMillis = rateLimitMillis;
            }
        }
        synchronized (taskLock) {
            scheduledTask = executor.schedule(this::pollAndEnqueue, firstDelayMillis, TimeUnit.MILLISECONDS);
        }
    }

    private void pollAndEnqueue() {
        long nextDelayMillis = pollIntervalMillis;
        try {
            if (pollTime != null) {
                pollTime.record(System.currentTimeMillis());
            }
            SourceResult<F> result = FDv2Polling.doPoll(requestor, codec, failures, logger,
                    selectorSource.getSelector(), false);
            if (result.getResultType() == SourceResultType.CHANGE_SET) {
                consecutiveSuccessfulPolls++;
                if (consecutiveSuccessfulPolls == RESET_THRESHOLD_SUCCESSFUL_POLLS) {
                    result = result.withResetThresholdMet();
                }
            }
            if (result.getResultType() == SourceResultType.STATUS) {
                SourceResult.Status status = result.getStatus();
                if (status != null && status.getState() == SourceSignal.INTERRUPTED) {
                    consecutiveSuccessfulPolls = 0;
                }
                if (status != null && status.getState() == SourceSignal.TERMINAL_ERROR) {
                    synchronized (taskLock) {
                        if (scheduledTask != null) {
                            scheduledTask.cancel(false);
                            scheduledTask = null;
                        }
                    }
                    closeRequestor();
                    // Through the shutdown future, so every current and later next() returns it at once.
                    shutdownFuture.set(result);
                    return;
                }
            }
            resultQueue.put(result);
            // A failure's Retry-After can push the next poll back, by up to an hour (DATASYSTEM 1.2.12.5).
            nextDelayMillis = RetryAfter.atLeast(pollIntervalMillis, result.getRetryAfterMillis());
        } catch (RuntimeException e) {
            // An exception must not escape: the executor would cancel the task silently, ending every later
            // poll with no error reported. The consumer hears of it as an interruption.
            LogHelpers.logExceptionAtErrorLevel(logger, e, "Unexpected exception in polling synchronizer task");
            consecutiveSuccessfulPolls = 0;
            resultQueue.put(SourceResult.<F>status(SourceResult.Status.interrupted(e), false));
        }
        scheduleNextPoll(nextDelayMillis);
    }

    /** Schedules the next poll, unless the synchronizer was closed or ended. */
    private void scheduleNextPoll(long delayMillis) {
        synchronized (taskLock) {
            if (scheduledTask == null) {
                return;
            }
            try {
                scheduledTask = executor.schedule(this::pollAndEnqueue, delayMillis, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException e) {
                scheduledTask = null;
            }
        }
    }

    @Override
    public AwaitFuture<SourceResult<F>> next() {
        return CoreFutures.anyOf(shutdownFuture, resultQueue.take());
    }

    @Override
    public void close() {
        synchronized (taskLock) {
            if (scheduledTask != null) {
                scheduledTask.cancel(false);
                scheduledTask = null;
            }
        }
        shutdownFuture.set(SourceResult.<F>status(SourceResult.Status.shutdown(), false));
        closeRequestor();
    }

    private void closeRequestor() {
        try {
            requestor.close();
        } catch (IOException ignored) {
        }
    }

    @Override
    public String name() {
        return "PollingSynchronizer(V2)";
    }
}
