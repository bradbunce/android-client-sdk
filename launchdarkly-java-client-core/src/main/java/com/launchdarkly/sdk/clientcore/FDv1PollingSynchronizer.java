package com.launchdarkly.sdk.clientcore;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.fdv2.ChangeSet;
import com.launchdarkly.sdk.fdv2.ChangeSetType;
import com.launchdarkly.sdk.fdv2.Selector;
import com.launchdarkly.sdk.fdv2.SourceResultType;
import com.launchdarkly.sdk.fdv2.SourceSignal;
import com.launchdarkly.sdk.json.SerializationException;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * FDv1 polling synchronizer, used as a fallback when the server signals through the {@code x-ld-fd-fallback}
 * response header that FDv2 endpoints are unavailable. Internal: not part of either SDK's public API.
 * <p>
 * Each poll fetches the full flag set through an {@link FDv1Fetcher} and delivers it as a full change set
 * with an empty selector, so it can stand in for an FDv2 synchronizer. Scheduling, the reset threshold and
 * shutdown work as in {@link FDv2PollingSynchronizer}.
 *
 * @param <F> the SDK's flag type
 */
public class FDv1PollingSynchronizer<F> implements Synchronizer<F> {
    /**
     * The number of consecutive successful polls that meets the reset threshold, the same as for an FDv2
     * polling synchronizer.
     */
    private static final int RESET_THRESHOLD_SUCCESSFUL_POLLS = 2;

    private final FDv1Fetcher fetcher;
    private final FlagCodec<F> codec;
    private final SourceFailures failures;
    private final LDLogger logger;
    private final AsyncQueue<SourceResult<F>> resultQueue = new AsyncQueue<>();
    private final AwaitFuture<SourceResult<F>> shutdownFuture = new AwaitFuture<>();

    private final ScheduledExecutorService executor;
    private final long pollIntervalMillis;
    private volatile ScheduledFuture<?> scheduledTask;
    private final Object taskLock = new Object();

    /**
     * Only {@link #pollAndEnqueue()} reads or writes this. Each poll schedules the next, so runs never
     * overlap.
     */
    private int consecutiveSuccessfulPolls = 0;

    /**
     * @param fetcher            the FDv1 transport, already bound to the context
     * @param executor           schedules the polls, on background threads
     * @param initialDelayMillis the wait before the first poll; 0 polls at once
     * @param pollIntervalMillis the wait from the end of one poll to the start of the next
     */
    public FDv1PollingSynchronizer(FDv1Fetcher fetcher, ScheduledExecutorService executor,
                                   long initialDelayMillis, long pollIntervalMillis, FlagCodec<F> codec,
                                   SourceFailures failures, LDLogger logger) {
        this.fetcher = fetcher;
        this.codec = codec;
        this.failures = failures;
        this.logger = logger;
        this.executor = executor;
        this.pollIntervalMillis = pollIntervalMillis;

        synchronized (taskLock) {
            scheduledTask = executor.schedule(this::pollAndEnqueue, initialDelayMillis, TimeUnit.MILLISECONDS);
        }
    }

    private void pollAndEnqueue() {
        long nextDelayMillis = pollIntervalMillis;
        try {
            SourceResult<F> result = doPoll();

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
                    // Through the shutdown future, so every current and later next() returns it at once.
                    shutdownFuture.set(result);
                    return;
                }
            }

            resultQueue.put(result);
            // A failure's Retry-After can push the next poll back, by up to an hour (DATASYSTEM 1.2.12.5).
            nextDelayMillis = RetryAfter.atLeast(pollIntervalMillis, result.getRetryAfterMillis());
        } catch (RuntimeException e) {
            // An exception must not escape: the executor would cancel the task silently.
            LogHelpers.logExceptionAtErrorLevel(logger, e, "Unexpected exception in FDv1 polling synchronizer task");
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

    /**
     * Fetches flags and turns the outcome into a result. Every outcome is classified inside the callback, so
     * the future always completes with a result, never an exception.
     */
    private SourceResult<F> doPoll() {
        final AwaitFuture<SourceResult<F>> resultFuture = new AwaitFuture<>();

        fetcher.fetch(new FDv1Fetcher.Callback() {
            @Override
            public void onSuccess(String json, String environmentId, boolean fdv1Fallback,
                                  Long fdv1FallbackTtlMillis) {
                try {
                    logger.debug("FDv1 fallback polling response received");
                    Map<String, F> flags = codec.fromFDv1Flags(json);
                    ChangeSet<Map<String, F>> changeSet = new ChangeSet<>(
                            ChangeSetType.Full, Selector.EMPTY, flags, environmentId, true);
                    // A directive on an FDv1 response renews the fallback's TTL (DATASYSTEM 1.6.4.6).
                    resultFuture.set(SourceResult.changeSet(changeSet, fdv1Fallback)
                            .withFdv1FallbackTtlMillis(fdv1FallbackTtlMillis));
                } catch (SerializationException e) {
                    LogHelpers.logExceptionAtErrorLevel(logger, e, "FDv1 fallback polling failed to parse response");
                    Exception failure = failures.failure("FDv1 fallback: invalid JSON response", e,
                            SourceFailures.Kind.INVALID_RESPONSE_BODY);
                    resultFuture.set(SourceResult.<F>status(SourceResult.Status.interrupted(failure), fdv1Fallback)
                            .withFdv1FallbackTtlMillis(fdv1FallbackTtlMillis));
                }
            }

            @Override
            public void onError(Throwable e, Long retryAfterMillis, boolean fdv1Fallback,
                                Long fdv1FallbackTtlMillis) {
                resultFuture.set(classifyError(e, retryAfterMillis).withFdv1Fallback(fdv1Fallback)
                        .withFdv1FallbackTtlMillis(fdv1FallbackTtlMillis));
            }
        });

        try {
            return resultFuture.get();
        } catch (InterruptedException e) {
            return SourceResult.status(SourceResult.Status.interrupted(e), false);
        } catch (Exception e) {
            // Should not happen: every callback path calls set(), never setException().
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            LogHelpers.logExceptionAtErrorLevel(logger, cause, "FDv1 fallback polling failed unexpectedly");
            return SourceResult.status(SourceResult.Status.interrupted(cause), false);
        }
    }

    /** Classifies a failed fetch: unexpected failures end the synchronizer, to be parked. */
    private SourceResult<F> classifyError(Throwable e, Long retryAfterMillis) {
        int code = failures.responseCodeOf(e);
        if (code >= 0) {
            if (code == 400) {
                logger.error("Received 400 response when fetching flag values. " +
                        "Please check recommended R8 and/or ProGuard settings");
            }
            boolean recoverable = HttpStatusCodes.isHttpErrorRecoverable(code);
            logger.warn("FDv1 fallback polling failed with HTTP {}", code);
            Exception failure = failures.invalidResponseCode(
                    "FDv1 fallback polling request failed", e, code, recoverable);
            SourceResult.Status status = recoverable
                    ? SourceResult.Status.interrupted(failure)
                    : SourceResult.Status.terminalError(failure);
            return SourceResult.<F>status(status, false).withRetryAfterMillis(retryAfterMillis);
        } else if (!HttpStatusCodes.isTransportFailureRecoverable(e)) {
            // An unexpected failure, such as an untrusted certificate, ends the synchronizer, so it is parked.
            LogHelpers.logExceptionAtErrorLevel(logger, e, "FDv1 fallback polling failed with a certificate error");
            return SourceResult.<F>status(SourceResult.Status.terminalError(e), false).withRetryAfterMillis(retryAfterMillis);
        } else if (e instanceof IOException) {
            LogHelpers.logExceptionAtErrorLevel(logger, e, "FDv1 fallback polling failed with network error");
            return SourceResult.<F>status(SourceResult.Status.interrupted(e), false).withRetryAfterMillis(retryAfterMillis);
        } else {
            LogHelpers.logExceptionAtErrorLevel(logger, e, "FDv1 fallback polling failed");
            return SourceResult.<F>status(SourceResult.Status.interrupted(e), false).withRetryAfterMillis(retryAfterMillis);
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
        try {
            fetcher.close();
        } catch (IOException ignored) {
        }
    }

    @Override
    public String name() {
        return "PollingSynchronizer(V1)";
    }
}
