package com.launchdarkly.sdk.clientcore;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.logging.LogValues;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.fdv2.ChangeSet;
import com.launchdarkly.sdk.fdv2.ChangeSetType;
import com.launchdarkly.sdk.fdv2.SourceResultType;
import com.launchdarkly.sdk.fdv2.SourceSignal;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * FDv2 data source that runs initializers then synchronizers, applying change sets
 * via {@link FDv2DataSourceSink}. Supports fallback (after INTERRUPTED timeout,
 * switch to next synchronizer) and recovery (when on non-prime synchronizer, try
 * to return to the first after timeout). Internal: not part of either SDK's public API.
 *
 * @param <F> the SDK's flag type
 */
public class FDv2DataSource<F> {

    private final LDLogger logger;
    private final LDContext evaluationContext;
    private final FDv2DataSourceSink<F> dataSourceUpdateSink;
    private final SourceFailures failures;
    private static final String FDV1_FALLBACK_MESSAGE =
            "Falling back to an FDv1 fallback synchronizer.";
    private static final String INITIALIZER_ERROR = "Initializer error: {}";
    private static final String INITIALIZER_CANCELLED = "Initializer cancelled: {}";
    private static final String INITIALIZER_INTERRUPTED = "Initializer interrupted: {}";

    /**
     * Default fallback timeout of 2 minutes.
     */
    public static final long DEFAULT_FALLBACK_TIMEOUT_MILLIS = TimeUnit.MINUTES.toMillis(2);

    /**
     * Default time a synchronizer may run without a valid result, from its start, before the data source falls
     * back to the next one: the "10s not initialized" fallback condition of DATASYSTEM v2's fallback sequence.
     */
    public static final long DEFAULT_FALLBACK_NOT_VALID_MILLIS = TimeUnit.SECONDS.toMillis(10);

    /** Default time on a fallback synchronizer before recovering to the primary one (CSFDV2 8.2.1). */
    public static final long DEFAULT_RECOVERY_TIMEOUT_MILLIS = TimeUnit.MINUTES.toMillis(5);

    /**
     * Default base of the park delay that follows an unexpected failure.
     */
    public static final long DEFAULT_PARK_INITIAL_DELAY_MILLIS = TimeUnit.MINUTES.toMillis(5);

    /**
     * Default maximum of the park delay.
     */
    public static final long DEFAULT_PARK_MAX_DELAY_MILLIS = TimeUnit.HOURS.toMillis(1);

    /**
     * Default base of the failover delay that follows a park.
     */
    public static final long DEFAULT_FAILOVER_DELAY_MILLIS = TimeUnit.SECONDS.toMillis(1);

    /**
     * Default duration of a fallback to FDv1, when the directive does not give one.
     */
    public static final long DEFAULT_FDV1_FALLBACK_TTL_MILLIS = TimeUnit.HOURS.toMillis(1);

    private final List<SourceFactory<Initializer<F>>> cacheInitializers;
    private final SourceManager<F> sourceManager;
    private final long fallbackTimeoutMillis;
    private final long fallbackNotValidMillis;
    private final SelectorSource selectorSource;
    /** The last failure that parked a synchronizer or came with a directive, for releasing start's callers. */
    private volatile Throwable lastFailure;
    private final long recoveryTimeoutMillis;
    private final long parkInitialDelayMillis;
    private final long parkMaxDelayMillis;
    private final long failoverDelayMillis;
    private final long defaultFDv1FallbackTtlMillis;
    private final Executor sharedExecutor;

    private final AtomicBoolean startCalled = new AtomicBoolean(false);
    private final AtomicBoolean startCompleted = new AtomicBoolean(false);
    private volatile Boolean startResult = null;
    private volatile Throwable startError = null;
    private final List<ResultCallback<Boolean>> pendingStartCallbacks = new ArrayList<>();
    private final AtomicBoolean stopCalled = new AtomicBoolean(false);
    private final AtomicBoolean stopCompleted = new AtomicBoolean(false);
    private final List<ResultCallback<Void>> pendingStopCallbacks = new ArrayList<>();

    /**
     * Avoid duplicate orchestration logs for the same synchronizer and {@link SourceSignal}.
     */
    private String lastLoggedSynchronizerDedupeName;

    private SourceSignal lastLoggedSynchronizerDedupeStatus;

    // This future is set by either the worker thread terminating or stop() being called.
    private final AwaitFuture<Throwable> shutdownCause = new AwaitFuture<>();
    /**
     * @param evaluationContext          the context to evaluate flags for
     * @param cacheInitializers          factories for initializers that load cached data; they run on the
     *                                   caller's thread in {@link #start}, before it returns, and their
     *                                   statuses are ignored
     * @param initializers               factories for one-shot initializers, tried in order
     * @param synchronizers              factories for recurring synchronizers, tried in order
     * @param fdv1FallbackSynchronizer   factory for the FDv1 fallback synchronizer, or null if none;
     *                                   appended after the regular synchronizers in a blocked state
     *                                   and only activated when the server sends the
     *                                   {@code x-ld-fd-fallback} header
     * @param dataSourceUpdateSink       sink to apply changesets and status updates to
     * @param sharedExecutor             executor used for internal background tasks; must have at least
     *                                   2 threads available for this data source to run properly.
     * @param failures                   makes the SDK's failure types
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
    public FDv2DataSource(
            LDContext evaluationContext,
            List<SourceFactory<Initializer<F>>> cacheInitializers,
            List<SourceFactory<Initializer<F>>> initializers,
            List<SourceFactory<Synchronizer<F>>> synchronizers,
            SourceFactory<Synchronizer<F>> fdv1FallbackSynchronizer,
            FDv2DataSourceSink<F> dataSourceUpdateSink,
            Executor sharedExecutor,
            SourceFailures failures,
            LDLogger logger,
            long fallbackTimeoutMillis,
            long recoveryTimeoutMillis,
            long parkInitialDelayMillis,
            long parkMaxDelayMillis,
            long failoverDelayMillis,
            long defaultFDv1FallbackTtlMillis
    ) {
        this(evaluationContext, cacheInitializers, initializers, synchronizers, fdv1FallbackSynchronizer,
                dataSourceUpdateSink, sharedExecutor, failures, logger, fallbackTimeoutMillis,
                DEFAULT_FALLBACK_NOT_VALID_MILLIS, recoveryTimeoutMillis, parkInitialDelayMillis, parkMaxDelayMillis,
                failoverDelayMillis, defaultFDv1FallbackTtlMillis, null);
    }

    /**
     * Like the other constructor, with the time a synchronizer may run without a valid result before the data
     * source falls back to the next one.
     *
     * @param fallbackNotValidMillis milliseconds from a synchronizer's start without a valid result before falling
     *                               back to the next synchronizer
     * @param selectorSource         the selector of the data the SDK holds, which tells whether a delta or an
     *                               up-to-date response has a basis to apply to (DATASYSTEM 1.1.8, 1.2.11); or null
     *                               to accept every such response, as if a basis were always held
     */
    public FDv2DataSource(
            LDContext evaluationContext,
            List<SourceFactory<Initializer<F>>> cacheInitializers,
            List<SourceFactory<Initializer<F>>> initializers,
            List<SourceFactory<Synchronizer<F>>> synchronizers,
            SourceFactory<Synchronizer<F>> fdv1FallbackSynchronizer,
            FDv2DataSourceSink<F> dataSourceUpdateSink,
            Executor sharedExecutor,
            SourceFailures failures,
            LDLogger logger,
            long fallbackTimeoutMillis,
            long fallbackNotValidMillis,
            long recoveryTimeoutMillis,
            long parkInitialDelayMillis,
            long parkMaxDelayMillis,
            long failoverDelayMillis,
            long defaultFDv1FallbackTtlMillis,
            SelectorSource selectorSource
    ) {
        this.evaluationContext = evaluationContext;
        this.dataSourceUpdateSink = dataSourceUpdateSink;
        this.failures = failures;
        this.logger = logger;
        this.cacheInitializers = new ArrayList<>(cacheInitializers);

        List<SynchronizerFactoryWithState<F>> allSynchronizers = new ArrayList<>();
        for (SourceFactory<Synchronizer<F>> factory : synchronizers) {
            allSynchronizers.add(new SynchronizerFactoryWithState<>(factory));
        }
        if (fdv1FallbackSynchronizer != null) {
            SynchronizerFactoryWithState<F> fdv1 = new SynchronizerFactoryWithState<>(fdv1FallbackSynchronizer, true);
            fdv1.block();
            allSynchronizers.add(fdv1);
        }

        // note that the source manager only uses the general initializers and not the cache initializers
        this.sourceManager = new SourceManager<>(allSynchronizers, new ArrayList<>(initializers));
        this.fallbackTimeoutMillis = fallbackTimeoutMillis;
        this.fallbackNotValidMillis = fallbackNotValidMillis;
        this.selectorSource = selectorSource;
        this.recoveryTimeoutMillis = recoveryTimeoutMillis;
        this.parkInitialDelayMillis = parkInitialDelayMillis;
        this.parkMaxDelayMillis = parkMaxDelayMillis;
        this.failoverDelayMillis = failoverDelayMillis;
        this.defaultFDv1FallbackTtlMillis = defaultFDv1FallbackTtlMillis;
        this.sharedExecutor = sharedExecutor;
    }

    /**
     * Starts the data source: runs the cache initializers on this thread, then the rest on the executor.
     * Every caller's callback hears the result of the first start.
     */
    public void start(ResultCallback<Boolean> resultCallback) {
        synchronized (pendingStartCallbacks) {
            // Late caller: the first start already finished, so replay its result immediately.
            if (startResult != null) {
                if (startResult) {
                    resultCallback.onSuccess(true);
                } else {
                    resultCallback.onError(startError);
                }
                return;
            }

            // Start is still in progress; queue the callback to be fired by tryCompleteStart.
            pendingStartCallbacks.add(resultCallback);
        }

        // Only the first caller spawns the background thread; subsequent callers just queued above.
        if (!startCalled.compareAndSet(false, true)) {
            return;
        }
        // Do not reset stopped here: it is initialized false and start() runs once. Resetting would
        // race with a concurrent stop() and could undo it, causing a spurious OFF/exhaustion report.
        LDContext context = evaluationContext;

        // This ensures cached data is available before the startup timeout begins,
        // matching FDv1 behavior where cache was loaded in ContextDataManager's constructor.
        // We assume cache initializers cannot return a selector.  If this assumption is invalid in the future,
        // the code in this class must be modified to complete start in such a case.
        runCacheInitializers(context, dataSourceUpdateSink, cacheInitializers);

        sharedExecutor.execute(() -> {
            try {
                if (!sourceManager.hasAvailableSources()) {
                    logger.warn(
                            "LaunchDarkly client will not connect to LaunchDarkly for feature flag data due to no initializers or synchronizers configured."
                    );
                    dataSourceUpdateSink.setStatus(FDv2DataSourceSink.State.VALID, null);
                    tryCompleteStart(true, null);
                    return; // this will go to the finally block and block until stop sets shutdownCause
                }

                if (sourceManager.hasInitializers()) {
                    runGeneralInitializers(context, dataSourceUpdateSink);
                }

                if (!sourceManager.hasFDv2Synchronizers() && !sourceManager.hasAvailableSynchronizers()) {
                    if (!startCompleted.get()) {
                        // try to claim this is the cause of the shutdown, but it might have already been set by an intentional stop().
                        shutdownCause.set(failures.failure("All initializers exhausted and there are no available synchronizers.", null, SourceFailures.Kind.UNKNOWN_ERROR));
                    }
                    return;
                }

                runSynchronizers(context, dataSourceUpdateSink);
                // try to claim this is the cause of the shutdown, but it might have already been set by an intentional stop().
                shutdownCause.set(failures.failure("All data source acquisition methods have been exhausted.", null, SourceFailures.Kind.UNKNOWN_ERROR));
            } catch (Throwable t) {
                logger.warn("FDv2DataSource error: {}", t.toString());
                shutdownCause.set(t);
            } finally {

                // Here we grab the cause of shutdown to report with the OFF status. This is done to ensure that
                // all status callbacks are handled by the worker thread. This future may have been set
                // by this thread itself, but it may have also been set by the stop() call via another thread.
                //
                // This intentionally blocks on this future in certain configurations and that may seem 
                // inefficient, but it simplifies the implementation. Such cases are rare in practice.
                Throwable cause;
                try {
                    cause = shutdownCause.get();
                } catch (Exception e) {
                    cause = e;
                }

                boolean intentional = cause instanceof CancellationException;
                dataSourceUpdateSink.setStatus(FDv2DataSourceSink.State.OFF, intentional ? null : cause);
                tryCompleteStart(false, cause); // must always provide cause with false success
                tryCompleteStop();
            }
        });
    }

    /**
     * Records the start result and notifies all callbacks (first and any subsequent start() callers).
     * No-op if start has already completed. If success is false, error is not null.
     */
    private void tryCompleteStart(boolean success, Throwable error) {
        // Idempotent: only the first call wins. Later calls (e.g. from runSynchronizers after
        // start already completed via an initializer) are silently ignored.
        if (!startCompleted.compareAndSet(false, true)) {
            return;
        }
        List<ResultCallback<Boolean>> toNotify;
        synchronized (pendingStartCallbacks) {
            startResult = success;
            startError = error;
            toNotify = new ArrayList<>(pendingStartCallbacks);
            pendingStartCallbacks.clear();
        }
        for (ResultCallback<Boolean> c : toNotify) {
            if (success) {
                c.onSuccess(true);
            } else {
                c.onError(error);
            }
        }
    }

    /**
     * Stops the data source. Every caller's callback is called once it has stopped.
     */
    public void stop(ResultCallback<Void> completionCallback) {
        synchronized (pendingStopCallbacks) {
            if (stopCompleted.get()) {
                // we have already stopped
                completionCallback.onSuccess(null);
                return;
            }

            // stopping is still in progress; queue the callback to be fired by tryCompleteStop.
            pendingStopCallbacks.add(completionCallback);
        }

        // Only the first call to stop does anything
        if (!stopCalled.compareAndSet(false, true)) {
            return;
        }

        shutdownCause.set(new CancellationException("Data source was stopped intentionally."));
        sourceManager.close(); // unblocks worker thread so it can shutdown

        // If the data source had never started, we need to complete the stop here
        if (!startCalled.get()) {
            tryCompleteStop();
        }
    }

    /**
     * Notifies all stop callbacks (if there are any).
     * No-op if stop has already completed.
     */
    private void tryCompleteStop() {
        // Idempotent: only the first call wins.
        if (!stopCompleted.compareAndSet(false, true)) {
            return;
        }

        List<ResultCallback<Void>> toNotify;
        synchronized (pendingStopCallbacks) {
            toNotify = new ArrayList<>(pendingStopCallbacks);
            pendingStopCallbacks.clear();
        }

        for (ResultCallback<Void> c : toNotify) {
            c.onSuccess(null);
        }
    }

    /**
     * Runs cache initializers that must run before start returns.
     *
     * This was added to maintain parity with Android SDK versions that load cached data
     * synchronously during startup.  When the Android SDK is major versioned and supports
     * specifying what types of data (cached, network) to wait for, this can be removed.
     */
    private void runCacheInitializers(
        LDContext context,
        FDv2DataSourceSink<F> sink,
        List<SourceFactory<Initializer<F>>> cacheInitializers
    ) {
        for (SourceFactory<Initializer<F>> factory : cacheInitializers) {
            Initializer<F> initializer = factory.build();
            try {
                SourceResult<F> result = initializer.run().get();

                switch (result.getResultType()) {
                    case CHANGE_SET:
                        ChangeSet<Map<String, F>> changeSet = result.getChangeSet();
                        if (changeSet != null) {
                            sink.apply(context, changeSet);
                        }
                        break;
                    case STATUS:
                        // intentionally ignored from cache initializers
                }
            } catch (ExecutionException e) {
                logger.warn(INITIALIZER_ERROR, e.getCause() != null ? e.getCause().toString() : e.toString());
            } catch (CancellationException e) {
                logger.warn(INITIALIZER_CANCELLED, e.toString());
            } catch (InterruptedException e) {
                logger.warn(INITIALIZER_INTERRUPTED, e.toString());
                return;
            } finally {
                try {
                    initializer.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private void runGeneralInitializers(
            LDContext context,
            FDv2DataSourceSink<F> sink
    ) {
        boolean anyDataReceived = false;
        Initializer<F> initializer = sourceManager.getNextInitializerAndSetActive();
        while (initializer != null) {
            String initializerName = initializer.name();
            logger.info("Initializer '{}' is starting.", initializerName);
            try {
                SourceResult<F> result = initializer.run().get();

                // FDv1 fallback takes priority over all other result processing.
                // The spec requires honoring the fallback signal from any response,
                // regardless of whether data was included or what the selector state is.
                if (result.isFdv1Fallback()) {
                    if (result.getResultType() == SourceResultType.CHANGE_SET) {
                        ChangeSet<Map<String, F>> changeSet = result.getChangeSet();
                        if (changeSet != null && canApply(changeSet)) {
                            sink.apply(context, changeSet);
                            // Only a payload with a selector that comes with the directive makes the data source ready.
                            if (!changeSet.getSelector().isEmpty()) {
                                sink.setStatus(FDv2DataSourceSink.State.VALID, null);
                                tryCompleteStart(true, null);
                            }
                        }
                    }
                    fallBackToFDv1(
                            sink,
                            fdv1FallbackTtlMillis(result),
                            result.getStatus() != null ? result.getStatus().getError() : null);
                    return;
                }

                switch (result.getResultType()) {
                    case CHANGE_SET:
                        ChangeSet<Map<String, F>> changeSet = result.getChangeSet();
                        if (!canApply(changeSet)) {
                            // An initializer asks for a full payload; anything else is a failed fetch (DATASYSTEM 1.1.8).
                            logger.warn("Initializer '{}' failed: it returned no full data set", initializerName);
                            sink.setStatus(FDv2DataSourceSink.State.INTERRUPTED, noBasisFailure());
                            break;
                        }
                        if (changeSet != null) {
                            sink.apply(context, changeSet);
                            if (changeSet.getType() != ChangeSetType.None) {
                                anyDataReceived = true;
                            }
                            // A non-empty selector means the payload is fully current; the
                            // initializer is done and synchronizers can take over from here.
                            if (!changeSet.getSelector().isEmpty()) {
                                sink.setStatus(FDv2DataSourceSink.State.VALID, null);
                                tryCompleteStart(true, null);
                                logger.info("Initialized via '{}'.", initializerName);
                                return;
                            }
                            // Empty selector: partial data received, keep trying remaining initializers.
                            logger.debug(
                                    "Initializer '{}' returned data with an empty selector; continuing with remaining initializers.",
                                    initializerName
                            );
                        }
                        break;
                    case STATUS:
                        SourceResult.Status status = result.getStatus();
                        if (status != null) {
                            switch (status.getState()) {
                                case INTERRUPTED:
                                case TERMINAL_ERROR:
                                    logger.warn(
                                        "Initializer '{}' failed: {}",
                                        initializerName,
                                        detailForThrowable(status.getError())
                                    );
                                    sink.setStatus(FDv2DataSourceSink.State.INTERRUPTED, status.getError());
                                    break;
                                case SHUTDOWN:
                                case GOODBYE:
                                    break;
                                default:
                                    break;
                            }
                        }
                        break;
                }
            } catch (ExecutionException e) {
                Throwable failure = e.getCause() != null ? e.getCause() : e;
                sink.setStatus(FDv2DataSourceSink.State.INTERRUPTED, failure);
                if (!stopCalled.get()
                        && !(failure instanceof CancellationException)
                        && !(failure instanceof InterruptedException)) {
                    logger.error(
                            "Error running initializer '{}': {}",
                            initializerName,
                            failure.getMessage() != null ? failure.getMessage() : LogValues.exceptionSummary(failure)
                    );
                }
            } catch (CancellationException e) {
                sink.setStatus(FDv2DataSourceSink.State.INTERRUPTED, e);
            } catch (InterruptedException e) {
                sink.setStatus(FDv2DataSourceSink.State.INTERRUPTED, e);
                Thread.currentThread().interrupt();
                return;
            }
            initializer = sourceManager.getNextInitializerAndSetActive();
        }
        // All initializers exhausted. If any gave us data (even without a final selector),
        // consider initialization successful and let synchronizers keep the data current.
        if (anyDataReceived) {
            sink.setStatus(FDv2DataSourceSink.State.VALID, null);
            tryCompleteStart(true, null);
        }
    }

    /**
     * Waits for the future to complete, until the given time, or until the data source is stopped.
     *
     * @param future the future to wait for
     * @param time   the time to stop waiting, or null to wait until the future completes
     * @return true if the future completed
     * @throws InterruptedException if the thread is interrupted while waiting
     */
    private boolean awaitUntil(Future<?> future, MonotonicTime time)
            throws InterruptedException {
        AwaitFuture<Object> waitEnded = new AwaitFuture<>();
        Future<Object> futureOrStopped = CoreFutures.<Object>anyOf(
                CoreFutures.fromFuture(future), shutdownCause, waitEnded);
        try {
            if (time == null) {
                futureOrStopped.get();
            } else {
                futureOrStopped.get(Math.max(0, MonotonicTime.now().nanosUntil(time)), TimeUnit.NANOSECONDS);
            }
        } catch (TimeoutException e) {
            return false;
        } catch (ExecutionException | CancellationException e) {
            // The future completed with an error, which the caller gets from the future.
        } finally {
            // Ends the race, so that anyOf removes its listeners from the long-lived shutdownCause.
            waitEnded.set(null);
        }
        return future.isDone();
    }

    /**
     * Gets the earliest of the given times.
     *
     * @param times the times, any of which may be null
     * @return the earliest time, or null if every time is null
     */
    private static MonotonicTime earliest(MonotonicTime... times) {
        MonotonicTime earliest = null;
        for (MonotonicTime time : times) {
            if (time != null && (earliest == null || time.isBefore(earliest))) {
                earliest = time;
            }
        }
        return earliest;
    }

    /**
     * Waits for the given time, or until the data source is stopped.
     *
     * @param time the time to wait
     * @param unit the unit of the time
     * @return true if the full time passed, or false if the data source was stopped
     */
    private boolean waitUnlessStopped(long time, TimeUnit unit) {
        try {
            shutdownCause.get(Math.max(0, time), unit);
            return false;
        } catch (TimeoutException e) {
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException e) {
            return false;
        }
    }

    /**
     * Subtracts a random jitter of up to half of the given delay.
     *
     * @param delayMillis the delay before jitter, in milliseconds
     * @return the delay after jitter, in milliseconds
     */
    private static long jittered(long delayMillis) {
        return delayMillis - ThreadLocalRandom.current().nextLong(delayMillis / 2 + 1);
    }

    /**
     * The time to stay on FDv1 after a fallback directive (CSFDV2 8.3): the server's TTL if it sent one of
     * at most the default, used without jitter; otherwise the default, less up to half of it as jitter.
     *
     * @param result the result that carried the directive
     * @return the fallback TTL, in milliseconds
     */
    private long fdv1FallbackTtlMillis(SourceResult<F> result) {
        Long serverTtl = result.getFdv1FallbackTtlMillis();
        if (serverTtl != null && serverTtl > 0 && serverTtl <= defaultFDv1FallbackTtlMillis) {
            return serverTtl;
        }
        return jittered(defaultFDv1FallbackTtlMillis);
    }

    /**
     * Computes the park delay for a synchronizer.
     *
     * @param parkCount        park count of the synchronizer, including current failure; must be 1 or greater
     * @param retryAfterMillis the server's {@code Retry-After} with the failure, or null
     * @return the park delay, in milliseconds
     */
    private long parkDelayMillis(int parkCount, Long retryAfterMillis) {
        double delayMillis = Math.min(
                parkInitialDelayMillis * Math.pow(2, parkCount - 1),
                parkMaxDelayMillis);
        // A Retry-After can lengthen the park, by up to an hour (DATASYSTEM 1.2.15.1).
        return RetryAfter.atLeast(jittered((long) delayMillis), retryAfterMillis);
    }

    /**
     * Parks the active synchronizer after an unexpected failure.
     *
     * @param synchronizerName the name of the active synchronizer, or null if it failed to build
     * @param error            the error that caused the park
     * @param retryAfterMillis the server's {@code Retry-After} with the error, or null
     */
    private void parkActiveSynchronizer(String synchronizerName, Throwable error, Long retryAfterMillis) {
        if (error != null) {
            lastFailure = error;
        }
        long parkDelayMillis = parkDelayMillis(sourceManager.incrementCurrentSynchronizerParkCount(),
                retryAfterMillis);
        sourceManager.parkCurrentSynchronizer(MonotonicTime.now().plusMillis(parkDelayMillis));
        logger.warn(
                "{} is backing off for {}s after an unexpected error ({}).",
                synchronizerName != null ? "Synchronizer '" + synchronizerName + "'"
                        : "A synchronizer that failed to build",
                TimeUnit.MILLISECONDS.toSeconds(parkDelayMillis),
                detailForThrowable(error));
    }

    /**
     * Falls back to FDv1 for the given time. If no FDv1 fallback synchronizer is configured, no synchronizer runs
     * until the fallback ends.
     *
     * @param sink             the sink for status updates
     * @param fallbackTtlMillis how long the fallback lasts, in milliseconds
     * @param error            the error that came with the directive, or null
     */
    private void fallBackToFDv1(
            FDv2DataSourceSink<F> sink,
            long fallbackTtlMillis,
            Throwable error
    ) {
        sourceManager.startFDv1Fallback(MonotonicTime.now().plusMillis(fallbackTtlMillis));
        if (sourceManager.hasFDv1Fallback()) {
            logger.info(FDV1_FALLBACK_MESSAGE);
        } else {
            logger.warn("Fallback to FDv1 was requested, but no FDv1 fallback synchronizer is configured.");
            if (error != null) {
                lastFailure = error;
            }
            sink.setStatus(FDv2DataSourceSink.State.INTERRUPTED, error);
            // Nothing runs until the fallback ends (DATASYSTEM 1.6.3), so anyone waiting for data is released.
            releaseStartCallers(error);
        }
        logger.info("FDv2 retry scheduled in {}s.", TimeUnit.MILLISECONDS.toSeconds(fallbackTtlMillis));
    }

    /**
     * Gets the next available synchronizer, builds it, and sets it active. If the FDv1 fallback has expired, this
     * first makes the FDv2 synchronizers available again. While no synchronizer is available, this waits for the
     * earliest unpark time or the end of the FDv1 fallback, whichever comes first. A synchronizer that fails to build
     * is parked, and the next available synchronizer is tried after the failover delay.
     *
     * @param sink the sink for status updates
     * @return the active synchronizer, or null if the data source was stopped
     */
    /**
     * Completes a start that is still waiting, with a failure, because no data is likely to arrive soon: every
     * synchronizer is parked, or a directive left no synchronizer running. The data source keeps running, and
     * any data that arrives later is still applied (RETRY 1.2.1 forbids giving up).
     *
     * @param error the failure to report, or null for the last one seen
     */
    private void releaseStartCallers(Throwable error) {
        if (startCompleted.get()) {
            return;
        }
        Throwable cause = error != null ? error : lastFailure;
        if (cause == null) {
            cause = failures.failure("No data source can run until a parked one is retried", null,
                    SourceFailures.Kind.UNKNOWN_ERROR);
        }
        tryCompleteStart(false, cause);
    }

    private Synchronizer<F> buildNextAvailableSynchronizer(FDv2DataSourceSink<F> sink) {
        while (!stopCalled.get()) {
            if (sourceManager.endFDv1FallbackIfExpired()) {
                logger.info("Fallback TTL elapsed, restarting FDv2 data sources.");
            }
            Synchronizer<F> synchronizer;
            try {
                synchronizer = sourceManager.getNextAvailableSynchronizerAndSetActive();
            } catch (RuntimeException e) {
                sink.setStatus(FDv2DataSourceSink.State.INTERRUPTED, e);
                parkActiveSynchronizer(null, e, null);
                if (!waitUnlessStopped(jittered(failoverDelayMillis), TimeUnit.MILLISECONDS)) {
                    return null;
                }
                continue;
            }
            if (synchronizer != null) {
                return synchronizer;
            }
            if (stopCalled.get()) {
                return null;
            }

            MonotonicTime earliestUnparkTime = sourceManager.getEarliestUnparkTime();
            MonotonicTime fallbackEndTime = sourceManager.getFDv1FallbackEndTime();
            long waitNanos;
            if (earliestUnparkTime == null && fallbackEndTime == null) {
                // This happens when the FDv1 fallback ends and no FDv2 synchronizer is configured.
                waitNanos = TimeUnit.MILLISECONDS.toNanos(parkInitialDelayMillis);
                logger.error("No synchronizer can be started; checking again in {}s.",
                        TimeUnit.NANOSECONDS.toSeconds(waitNanos));
            } else if (earliestUnparkTime == null) {
                waitNanos = MonotonicTime.now().nanosUntil(fallbackEndTime);
                logger.warn("No synchronizer is available until the FDv1 fallback ends in {}s.",
                        Math.max(0, TimeUnit.NANOSECONDS.toSeconds(waitNanos)));
            } else {
                MonotonicTime earliest = earliest(earliestUnparkTime, fallbackEndTime);
                waitNanos = MonotonicTime.now().nanosUntil(earliest);
                logger.warn("All synchronizers are backing off for at least {}s.",
                        Math.max(0, TimeUnit.NANOSECONDS.toSeconds(waitNanos)));
            }
            // No synchronizer is running until the wait ends, so anyone waiting for data is released.
            sink.setStatus(FDv2DataSourceSink.State.INTERRUPTED, null);
            releaseStartCallers(null);
            if (!waitUnlessStopped(waitNanos, TimeUnit.NANOSECONDS)) {
                return null;
            }
            // Start the most-preferred synchronizer that is no longer parked.
            sourceManager.resetSourceIndex();
        }
        return null;
    }

    /**
     * Whether the SDK holds a basis, a payload with a selector, that a delta or an up-to-date response can apply
     * to. Without a selector source this is unknown, and counts as yes.
     */
    private boolean holdsBasis() {
        return selectorSource == null || !selectorSource.getSelector().isEmpty();
    }

    /**
     * Whether a change set can be applied: a full payload always can, while a delta or an up-to-date response
     * needs a basis (DATASYSTEM 1.1.8, 1.2.11).
     */
    private boolean canApply(ChangeSet<Map<String, F>> changeSet) {
        return changeSet == null || changeSet.getType() == ChangeSetType.Full || holdsBasis();
    }

    private Exception noBasisFailure() {
        return failures.failure("Received changes without a basis to apply them to", null,
                SourceFailures.Kind.INVALID_RESPONSE_BODY);
    }

    private static String detailForThrowable(Throwable error) {
        if (error == null) {
            return "unknown error";
        }
        String message = error.getMessage();
        if (message != null && !message.isEmpty()) {
            return message;
        }
        return error.toString();
    }

    private void resetSynchronizerStatusDedupe() {
        lastLoggedSynchronizerDedupeName = null;
        lastLoggedSynchronizerDedupeStatus = null;
    }

    private void maybeLogSynchronizerStatusChange(String sourceName, SourceSignal state) {
        if (state == SourceSignal.GOODBYE) {
            return;
        }
        if (sourceName != null
                && sourceName.equals(lastLoggedSynchronizerDedupeName)
                && state == lastLoggedSynchronizerDedupeStatus) {
            return;
        }
        lastLoggedSynchronizerDedupeName = sourceName;
        lastLoggedSynchronizerDedupeStatus = state;
        logger.info("Synchronizer '{}' reported status: {}.", sourceName, state.name());
    }

    private void runSynchronizers(
            LDContext context,
            FDv2DataSourceSink<F> sink
    ) {
        try {
            Synchronizer<F> synchronizer = buildNextAvailableSynchronizer(sink);
            while (synchronizer != null) {
                String synchronizerName = synchronizer.name();
                logger.info("Synchronizer '{}' is starting.", synchronizerName);
                resetSynchronizerStatusDedupe();
                boolean parked = false;
                try {
                    boolean running = true;
                    // Fallback and recovery apply only when another synchronizer can take over.
                    boolean canFallBack = sourceManager.getAvailableSynchronizerCount() > 1;
                    boolean canRecover = canFallBack && !sourceManager.isPrimeSynchronizer();
                    MonotonicTime recoveryTime = canRecover
                            ? MonotonicTime.now().plusMillis(recoveryTimeoutMillis) : null;
                    // A synchronizer that produces nothing valid soon after it starts is treated as failing.
                    MonotonicTime fallbackTime = canFallBack
                            ? MonotonicTime.now().plusMillis(fallbackNotValidMillis) : null;
                    // True once the loop has seen the deadline pass.
                    boolean recoveryMet = false;
                    boolean fallbackMet = false;
                    // The result the loop is waiting for, or null if it has not asked the synchronizer for one.
                    Future<SourceResult<F>> nextFuture = null;
                    while (running) {
                        if (stopCalled.get()) {
                            return;
                        }
                        if (nextFuture == null) {
                            nextFuture = synchronizer.next();
                        }

                        // Wait for the next result, or for the next deadline that the loop has not seen pass.
                        MonotonicTime wakeTime = earliest(
                                recoveryMet ? null : recoveryTime,
                                fallbackMet ? null : fallbackTime,
                                sourceManager.getEarliestUnparkTime(),
                                sourceManager.getFDv1FallbackEndTime());
                        if (awaitUntil(nextFuture, wakeTime)) {
                            SourceResult<F> result = nextFuture.get();
                            // The pending result has arrived.
                            nextFuture = null;

                            if (result.isResetThresholdMet()) {
                                sourceManager.resetCurrentSynchronizerParkCount();
                            }

                            switch (result.getResultType()) {
                                case CHANGE_SET:
                                    if (!canApply(result.getChangeSet())) {
                                        // A delta or an up-to-date response with no basis held is an interruption, not
                                        // applied and not making the data source ready (DATASYSTEM 1.2.11).
                                        maybeLogSynchronizerStatusChange(synchronizer.name(), SourceSignal.INTERRUPTED);
                                        logger.warn("Synchronizer '{}' received changes without a basis; ignoring them.",
                                                synchronizer.name());
                                        if (canFallBack) {
                                            fallbackTime = earliest(fallbackTime,
                                                    MonotonicTime.now().plusMillis(fallbackTimeoutMillis));
                                        }
                                        sink.setStatus(FDv2DataSourceSink.State.INTERRUPTED, noBasisFailure());
                                        break;
                                    }
                                    resetSynchronizerStatusDedupe();
                                    // The synchronizer is healthy, so it no longer needs to fall back.
                                    fallbackTime = null;
                                    fallbackMet = false;
                                    ChangeSet<Map<String, F>> changeSet = result.getChangeSet();
                                    if (changeSet != null) {
                                        sink.apply(context, changeSet);
                                        sink.setStatus(FDv2DataSourceSink.State.VALID, null);
                                        tryCompleteStart(true, null);
                                    }
                                    break;
                                case STATUS:
                                    SourceResult.Status status = result.getStatus();
                                    if (status != null) {
                                        switch (status.getState()) {
                                            case INTERRUPTED:
                                                maybeLogSynchronizerStatusChange(
                                                        synchronizer.name(),
                                                        status.getState()
                                                );
                                                // The fallback timeout runs from the first interruption, unless the
                                                // not-valid timeout from the start comes sooner.
                                                if (canFallBack) {
                                                    fallbackTime = earliest(fallbackTime,
                                                            MonotonicTime.now().plusMillis(fallbackTimeoutMillis));
                                                }
                                                sink.setStatus(FDv2DataSourceSink.State.INTERRUPTED, status.getError());
                                                break;
                                            case SHUTDOWN:
                                                maybeLogSynchronizerStatusChange(
                                                        synchronizer.name(),
                                                        status.getState()
                                                );
                                                if (stopCalled.get()) {
                                                    // Stopping the data source shut down the synchronizer.
                                                    logger.debug("Synchronizer shutdown.");
                                                    return;
                                                }
                                                // The synchronizer shut down by itself, so park it.
                                                Throwable shutdownError = status.getError() != null
                                                        ? status.getError()
                                                        : failures.failure("Synchronizer shut down unexpectedly", null, SourceFailures.Kind.UNKNOWN_ERROR);
                                                parkActiveSynchronizer(synchronizer.name(), shutdownError, result.getRetryAfterMillis());
                                                parked = true;
                                                running = false;
                                                sink.setStatus(FDv2DataSourceSink.State.INTERRUPTED, shutdownError);
                                                break;
                                            case TERMINAL_ERROR:
                                                maybeLogSynchronizerStatusChange(
                                                        synchronizer.name(),
                                                        status.getState()
                                                );
                                                parkActiveSynchronizer(synchronizer.name(), status.getError(), result.getRetryAfterMillis());
                                                parked = true;
                                                running = false;
                                                sink.setStatus(FDv2DataSourceSink.State.INTERRUPTED, status.getError());
                                                break;
                                            case GOODBYE:
                                                // We let the synchronizer handle this internally.
                                                break;
                                            default:
                                                break;
                                        }
                                    }
                                    break;
                            }

                            // After processing the result, check whether the server signaled
                            // that this environment should fall back to FDv1 (via the
                            // x-ld-fd-fallback response header). We check regardless of
                            // whether the synchronizer is still running — a terminal error
                            // response can still carry the fallback header, and the server's
                            // instruction to use FDv1 should take precedence.
                            if (result.isFdv1Fallback()) {
                                if (sourceManager.isCurrentSynchronizerFDv1Fallback()) {
                                    // A directive during the FDv1 fallback replaces its TTL, and FDv1 keeps running.
                                    long fallbackTtlMillis = fdv1FallbackTtlMillis(result);
                                    sourceManager.startFDv1Fallback(MonotonicTime.now().plusMillis(fallbackTtlMillis));
                                    logger.info("FDv2 retry scheduled in {}s.",
                                            TimeUnit.MILLISECONDS.toSeconds(fallbackTtlMillis));
                                } else {
                                    // A directive to fall back to FDv1 ends the run of an FDv2 synchronizer.
                                    fallBackToFDv1(
                                            sink,
                                            fdv1FallbackTtlMillis(result),
                                            result.getStatus() != null ? result.getStatus().getError() : null);
                                    // The directive takes over, so there is no failover delay after a park.
                                    parked = false;
                                    running = false;
                                }
                            }
                        }
                        if (!running) {
                            break;
                        }

                        // Check every deadline against the current time.
                        MonotonicTime now = MonotonicTime.now();
                        sourceManager.unparkExpiredSynchronizers();
                        if (sourceManager.endFDv1FallbackIfExpired()) {
                            logger.info("Fallback TTL elapsed, restarting FDv2 data sources.");
                            break;
                        }
                        boolean recoveryJustMet = !recoveryMet && recoveryTime != null && !now.isBefore(recoveryTime);
                        boolean fallbackJustMet = !fallbackMet && fallbackTime != null && !now.isBefore(fallbackTime);
                        recoveryMet = recoveryMet || recoveryJustMet;
                        fallbackMet = fallbackMet || fallbackJustMet;

                        // Recovery takes precedence over fallback.
                        if (recoveryMet && sourceManager.hasMorePreferredAvailableSynchronizer()) {
                            // For recovery, start the search for the next synchronizer at the first one.
                            sourceManager.resetSourceIndex();
                            logger.info(
                                    "Recovery condition met, moving from synchronizer '{}' to primary synchronizer.",
                                    synchronizer.name()
                            );
                            break;
                        }
                        if (fallbackMet && sourceManager.hasOtherAvailableSynchronizer()) {
                            logger.info(
                                    "Fallback condition met, falling back from synchronizer '{}'.",
                                    synchronizer.name()
                            );
                            break;
                        }

                        // Keep running this synchronizer.
                        if (fallbackJustMet) {
                            logger.info(
                                    "Fallback condition met, but no other synchronizer is available; continuing with synchronizer '{}'.",
                                    synchronizer.name()
                            );
                        }
                        if (recoveryJustMet) {
                            logger.info(
                                    "Recovery condition met, but no more-preferred synchronizer is available; continuing with synchronizer '{}'.",
                                    synchronizer.name()
                            );
                        }
                    }
                } catch (ExecutionException | RuntimeException e) {
                    Throwable failure = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
                    sink.setStatus(FDv2DataSourceSink.State.INTERRUPTED, failure);
                    if (!stopCalled.get()
                            && !(failure instanceof CancellationException)
                            && !(failure instanceof InterruptedException)) {
                        logger.error(
                                "Error running synchronizer '{}': {}",
                                synchronizer.name(),
                                failure.getMessage() != null ? failure.getMessage() : LogValues.exceptionSummary(failure)
                        );
                    }
                    parkActiveSynchronizer(synchronizer.name(), failure, null);
                    parked = true;
                } catch (InterruptedException e) {
                    sink.setStatus(FDv2DataSourceSink.State.INTERRUPTED, e);
                    Thread.currentThread().interrupt();
                    return;
                }
                // The run of this synchronizer has ended, so stop it.
                sourceManager.closeActiveSource();

                if (parked && !waitUnlessStopped(jittered(failoverDelayMillis), TimeUnit.MILLISECONDS)) {
                    break;
                }
                synchronizer = buildNextAvailableSynchronizer(sink);
            }
        } catch (Exception e) {
            logger.error("Unexpected error in data source: {}", e.toString());
        } finally {
            sourceManager.close();
        }
    }
}
