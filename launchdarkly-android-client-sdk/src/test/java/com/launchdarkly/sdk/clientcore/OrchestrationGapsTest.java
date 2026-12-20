package com.launchdarkly.sdk.clientcore;

import static com.launchdarkly.sdk.clientcore.FDv2ServerHeadersTest.FAILURES;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.clientcore.FDv2ServerHeadersTest.QueuedSynchronizer;
import com.launchdarkly.sdk.fdv2.ChangeSet;
import com.launchdarkly.sdk.fdv2.ChangeSetType;
import com.launchdarkly.sdk.fdv2.Selector;
import com.launchdarkly.sdk.fdv2.SourceSignal;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** The desktop SDK's orchestration behaviors, as core's {@link FDv2DataSource} now has them. */
public class OrchestrationGapsTest {
    @Rule
    public Timeout globalTimeout = Timeout.seconds(15);

    private static final LDContext CONTEXT = LDContext.create("context-key");
    private static final LDLogger LOGGER = LDLogger.none();

    private final ScheduledExecutorService executor = Executors.newScheduledThreadPool(4);
    private final List<FDv2DataSource<String>> started = new ArrayList<>();

    @After
    public void tearDown() {
        for (FDv2DataSource<String> dataSource : started) {
            dataSource.stop(new ResultCallback<Void>() {
                @Override
                public void onSuccess(Void result) {
                }

                @Override
                public void onError(Throwable error) {
                }
            });
        }
        executor.shutdownNow();
    }

    static ChangeSet<Map<String, String>> full(boolean withSelector) {
        return new ChangeSet<>(ChangeSetType.Full, withSelector ? Selector.make(1, "state-1") : Selector.EMPTY,
                new HashMap<String, String>(), null, true);
    }

    static SourceResult<String> result(ChangeSet<Map<String, String>> changeSet) {
        return SourceResult.changeSet(changeSet, false);
    }

    static ChangeSet<Map<String, String>> changes(ChangeSetType type) {
        return new ChangeSet<>(type, type == ChangeSetType.None ? Selector.EMPTY : Selector.make(2, "state-2"),
                new HashMap<String, String>(), null, true);
    }

    /** Records what the data source applies and reports. */
    static final class RecordingSink implements FDv2DataSourceSink<String> {
        final BlockingQueue<ChangeSetType> applied = new LinkedBlockingQueue<>();
        final BlockingQueue<State> statuses = new LinkedBlockingQueue<>();

        @Override
        public void apply(LDContext context, ChangeSet<Map<String, String>> changeSet) {
            applied.add(changeSet.getType());
        }

        @Override
        public void setStatus(State state, Throwable failure) {
            statuses.add(state);
        }
    }

    /** The outcome of a data source's start. */
    static final class StartResult implements ResultCallback<Boolean> {
        final CountDownLatch done = new CountDownLatch(1);
        volatile Boolean success;
        volatile Throwable error;

        @Override
        public void onSuccess(Boolean result) {
            success = true;
            done.countDown();
        }

        @Override
        public void onError(Throwable e) {
            success = false;
            error = e;
            done.countDown();
        }
    }

    private static final SelectorSource NO_BASIS = () -> Selector.EMPTY;
    private static final SelectorSource BASIS = () -> Selector.make(1, "state-1");

    private FDv2DataSource<String> dataSource(List<SourceFactory<Initializer<String>>> initializers,
                                              List<SourceFactory<Synchronizer<String>>> synchronizers,
                                              long fallbackNotValidMillis) {
        return dataSource(Collections.<SourceFactory<Initializer<String>>>emptyList(), initializers, synchronizers,
                new FDv2ServerHeadersTest.NullSink(), fallbackNotValidMillis, null);
    }

    private FDv2DataSource<String> dataSource(List<SourceFactory<Initializer<String>>> cacheInitializers,
                                              List<SourceFactory<Initializer<String>>> initializers,
                                              List<SourceFactory<Synchronizer<String>>> synchronizers,
                                              FDv2DataSourceSink<String> sink, long fallbackNotValidMillis,
                                              SelectorSource selectorSource) {
        return dataSource(cacheInitializers, initializers, synchronizers, null, sink, fallbackNotValidMillis,
                selectorSource);
    }

    private FDv2DataSource<String> dataSource(List<SourceFactory<Initializer<String>>> cacheInitializers,
                                              List<SourceFactory<Initializer<String>>> initializers,
                                              List<SourceFactory<Synchronizer<String>>> synchronizers,
                                              SourceFactory<Synchronizer<String>> fdv1,
                                              FDv2DataSourceSink<String> sink, long fallbackNotValidMillis,
                                              SelectorSource selectorSource) {
        return new FDv2DataSource<>(CONTEXT, cacheInitializers, initializers, synchronizers, fdv1, sink, executor,
                FAILURES, LOGGER, 120_000, fallbackNotValidMillis, 300_000, 60_000, 60_000, 10,
                FDv2DataSource.DEFAULT_FDV1_FALLBACK_TTL_MILLIS, selectorSource);
    }

    private StartResult start(FDv2DataSource<String> dataSource) {
        started.add(dataSource);
        StartResult result = new StartResult();
        dataSource.start(result);
        return result;
    }

    private static SourceFactory<Initializer<String>> initializer(SourceResult<String> result) {
        return () -> new Initializer<String>() {
            @Override
            public Future<SourceResult<String>> run() {
                return AwaitFuture.completed(result);
            }

            @Override
            public void close() {
            }
        };
    }

    private static List<SourceFactory<Initializer<String>>> none() {
        return Collections.emptyList();
    }

    private static List<SourceFactory<Synchronizer<String>>> noSynchronizers() {
        return Collections.emptyList();
    }

    /** A factory for the secondary synchronizer, which records when it is first built. */
    private static SourceFactory<Synchronizer<String>> recordingSecondary(AtomicLong builtAt, CountDownLatch built) {
        return () -> {
            if (builtAt.compareAndSet(0, System.nanoTime())) {
                built.countDown();
            }
            return new QueuedSynchronizer();
        };
    }

    @Test
    public void aSynchronizerWithNoValidResultSoonAfterStartingFallsBack() throws Exception {
        AtomicLong secondaryBuiltAt = new AtomicLong();
        CountDownLatch secondaryBuilt = new CountDownLatch(1);
        long startedAt = System.nanoTime();
        // The primary never produces a result, so only the not-valid timeout can move off it.
        start(dataSource(Collections.<SourceFactory<Initializer<String>>>emptyList(),
                Arrays.<SourceFactory<Synchronizer<String>>>asList(QueuedSynchronizer::new,
                        recordingSecondary(secondaryBuiltAt, secondaryBuilt)), 300));

        assertTrue(secondaryBuilt.await(5, TimeUnit.SECONDS));
        long waitedMillis = TimeUnit.NANOSECONDS.toMillis(secondaryBuiltAt.get() - startedAt);
        assertTrue("fell back after " + waitedMillis + " ms", waitedMillis >= 250);
    }

    @Test
    public void aValidResultCancelsTheNotValidFallback() throws Exception {
        AtomicLong secondaryBuiltAt = new AtomicLong();
        CountDownLatch secondaryBuilt = new CountDownLatch(1);
        start(dataSource(Collections.<SourceFactory<Initializer<String>>>emptyList(),
                Arrays.<SourceFactory<Synchronizer<String>>>asList(() -> new QueuedSynchronizer(result(full(true))),
                        recordingSecondary(secondaryBuiltAt, secondaryBuilt)), 200));

        assertFalse(secondaryBuilt.await(800, TimeUnit.MILLISECONDS));
    }

    @Test
    public void theDefaultNotValidTimeoutIsTenSeconds() {
        assertEquals(10_000, FDv2DataSource.DEFAULT_FALLBACK_NOT_VALID_MILLIS);
    }

    // -- a delta or an up-to-date response needs a basis (DATASYSTEM 1.1.8, 1.2.11) --

    @Test
    public void anInitializerDeltaIsAFailedFetchAndTheNextInitializerRuns() throws Exception {
        RecordingSink sink = new RecordingSink();
        StartResult start = start(dataSource(none(),
                Arrays.asList(initializer(result(changes(ChangeSetType.Partial))), initializer(result(full(true)))),
                noSynchronizers(), sink, 10_000, NO_BASIS));

        assertTrue(start.done.await(5, TimeUnit.SECONDS));
        assertTrue(start.success);
        assertEquals(ChangeSetType.Full, sink.applied.poll(5, TimeUnit.SECONDS));
        assertNull(sink.applied.poll(100, TimeUnit.MILLISECONDS));
    }

    @Test
    public void anInitializerUpToDateResponseIsAFailedFetch() throws Exception {
        RecordingSink sink = new RecordingSink();
        StartResult start = start(dataSource(none(),
                Collections.singletonList(initializer(result(changes(ChangeSetType.None)))),
                noSynchronizers(), sink, 10_000, NO_BASIS));

        // Nothing was applied, so the data source is not ready.
        assertTrue(start.done.await(5, TimeUnit.SECONDS));
        assertFalse(start.success);
        assertTrue(sink.applied.isEmpty());
        assertTrue(sink.statuses.contains(FDv2DataSourceSink.State.INTERRUPTED));
    }

    @Test
    public void aSynchronizerDeltaWithNoBasisIsAnInterruption() throws Exception {
        RecordingSink sink = new RecordingSink();
        StartResult start = start(dataSource(none(), none(),
                Collections.<SourceFactory<Synchronizer<String>>>singletonList(
                        () -> new QueuedSynchronizer(result(changes(ChangeSetType.Partial)),
                                result(changes(ChangeSetType.None)))),
                sink, 10_000, NO_BASIS));

        assertEquals(FDv2DataSourceSink.State.INTERRUPTED, sink.statuses.poll(5, TimeUnit.SECONDS));
        assertEquals(FDv2DataSourceSink.State.INTERRUPTED, sink.statuses.poll(5, TimeUnit.SECONDS));
        assertTrue(sink.applied.isEmpty());
        assertFalse(start.done.await(200, TimeUnit.MILLISECONDS));
    }

    @Test
    public void aSynchronizerDeltaWithABasisIsApplied() throws Exception {
        RecordingSink sink = new RecordingSink();
        StartResult start = start(dataSource(none(), none(),
                Collections.<SourceFactory<Synchronizer<String>>>singletonList(
                        () -> new QueuedSynchronizer(result(changes(ChangeSetType.Partial)))),
                sink, 10_000, BASIS));

        assertEquals(ChangeSetType.Partial, sink.applied.poll(5, TimeUnit.SECONDS));
        assertTrue(start.done.await(5, TimeUnit.SECONDS));
        assertTrue(start.success);
    }

    @Test
    public void aSynchronizerFullPayloadWithoutASelectorMakesTheDataSourceReady() throws Exception {
        // DATASYSTEM 1.2.10: a full payload from a synchronizer raises readiness, selector or not.
        RecordingSink sink = new RecordingSink();
        StartResult start = start(dataSource(none(), none(),
                Collections.<SourceFactory<Synchronizer<String>>>singletonList(
                        () -> new QueuedSynchronizer(result(full(false)))),
                sink, 10_000, NO_BASIS));

        assertTrue(start.done.await(5, TimeUnit.SECONDS));
        assertTrue(start.success);
        assertEquals(ChangeSetType.Full, sink.applied.poll(5, TimeUnit.SECONDS));
    }

    @Test
    public void aCacheMissWithNothingElseConfiguredStillCompletesStart() throws Exception {
        // CONNMODE 4.1.1.3: with only the cache to rely on, a miss still completes initialization.
        StartResult start = start(dataSource(
                Collections.singletonList(initializer(result(changes(ChangeSetType.None)))), none(),
                noSynchronizers(), new RecordingSink(), 10_000, NO_BASIS));

        assertTrue(start.done.await(5, TimeUnit.SECONDS));
        assertTrue(start.success);
    }

    // -- releasing start's callers when no data is coming soon --

    private static SourceResult<String> unexpected(String message) {
        return SourceResult.status(SourceResult.Status.terminalError(new Exception(message)), false);
    }

    private static SourceResult<String> directive() {
        return SourceResult.status(SourceResult.Status.interrupted(new Exception("directed to FDv1")), true);
    }

    @Test
    public void startFailsOnceEverySynchronizerIsParked() throws Exception {
        RecordingSink sink = new RecordingSink();
        // The only synchronizer fails for good and is parked for a minute.
        StartResult start = start(dataSource(none(), none(),
                Collections.<SourceFactory<Synchronizer<String>>>singletonList(
                        () -> new QueuedSynchronizer(unexpected("HTTP 401"))),
                sink, 10_000, NO_BASIS));

        assertTrue(start.done.await(5, TimeUnit.SECONDS));
        assertFalse(start.success);
        assertEquals("HTTP 401", start.error.getMessage());
        // The data source keeps running: it is interrupted, not off.
        assertFalse(sink.statuses.contains(FDv2DataSourceSink.State.OFF));
    }

    @Test
    public void startWaitsWhileAnotherSynchronizerCanRun() throws Exception {
        StartResult start = start(dataSource(none(), none(),
                Arrays.<SourceFactory<Synchronizer<String>>>asList(
                        () -> new QueuedSynchronizer(unexpected("HTTP 401")), QueuedSynchronizer::new),
                new RecordingSink(), 10_000, NO_BASIS));

        assertFalse(start.done.await(500, TimeUnit.MILLISECONDS));
    }

    @Test
    public void startFailsOnADirectiveWithNoFDv1FallbackConfigured() throws Exception {
        StartResult start = start(dataSource(none(), none(),
                Collections.<SourceFactory<Synchronizer<String>>>singletonList(
                        () -> new QueuedSynchronizer(directive())),
                new RecordingSink(), 10_000, NO_BASIS));

        assertTrue(start.done.await(5, TimeUnit.SECONDS));
        assertFalse(start.success);
        assertEquals("directed to FDv1", start.error.getMessage());
    }

    @Test
    public void startFailsWhenTheFDv1FallbackIsParked() throws Exception {
        AtomicLong fdv1Builds = new AtomicLong();
        AtomicLong fdv2Builds = new AtomicLong();
        StartResult start = start(dataSource(none(), none(),
                Collections.<SourceFactory<Synchronizer<String>>>singletonList(() -> {
                    fdv2Builds.incrementAndGet();
                    return new QueuedSynchronizer(directive());
                }),
                () -> {
                    fdv1Builds.incrementAndGet();
                    return new QueuedSynchronizer(unexpected("FDv1 HTTP 401"));
                },
                new RecordingSink(), 10_000, NO_BASIS));

        assertTrue(start.done.await(5, TimeUnit.SECONDS));
        assertFalse(start.success);
        assertEquals("FDv1 HTTP 401", start.error.getMessage());
        // While the FDv1 fallback is parked, nothing else runs (DATASYSTEM 1.6.7.1).
        Thread.sleep(300);
        assertEquals(1, fdv1Builds.get());
        assertEquals(1, fdv2Builds.get());
    }

    // -- the FDv1 fallback: a directive on its responses, and its park and restart (DATASYSTEM 1.6.4.6, 1.6.7) --

    private static FDv1Fetcher fetcher(java.util.function.Consumer<FDv1Fetcher.Callback> onFetch) {
        return new FDv1Fetcher() {
            @Override
            public void fetch(Callback callback) {
                onFetch.accept(callback);
            }

            @Override
            public void close() {
            }
        };
    }

    @Test
    public void theFDv1SynchronizerReportsADirectiveOnItsResponses() throws Exception {
        FDv1PollingSynchronizer<String> success = new FDv1PollingSynchronizer<>(
                fetcher(cb -> cb.onSuccess("{}", "env", true, 120_000L)), executor, 0, 60_000,
                FDv2ServerHeadersTest.CODEC, FAILURES, LOGGER);
        FDv1PollingSynchronizer<String> failure = new FDv1PollingSynchronizer<>(
                fetcher(cb -> cb.onError(new java.io.IOException("reset"), null, true, null)), executor, 0, 60_000,
                FDv2ServerHeadersTest.CODEC, FAILURES, LOGGER);
        try {
            SourceResult<String> withData = success.next().get(5, TimeUnit.SECONDS);
            assertTrue(withData.isFdv1Fallback());
            assertEquals(Long.valueOf(120_000), withData.getFdv1FallbackTtlMillis());
            assertEquals(ChangeSetType.Full, withData.getChangeSet().getType());

            SourceResult<String> withError = failure.next().get(5, TimeUnit.SECONDS);
            assertTrue(withError.isFdv1Fallback());
            assertEquals(SourceSignal.INTERRUPTED, withError.getStatus().getState());
        } finally {
            success.close();
            failure.close();
        }
    }

    @Test
    public void aDirectiveOnAnFDv1ResponseRenewsTheTtlWithoutRestartingFDv1() throws Exception {
        AtomicLong fdv2Builds = new AtomicLong();
        AtomicLong fdv1Builds = new AtomicLong();
        CountDownLatch fdv2Retried = new CountDownLatch(1);
        // FDv2 directs a fallback with the default TTL of an hour; FDv1's response shortens it to 300 ms.
        start(dataSource(none(), none(),
                Collections.<SourceFactory<Synchronizer<String>>>singletonList(() -> {
                    if (fdv2Builds.incrementAndGet() == 2) {
                        fdv2Retried.countDown();
                    }
                    return new QueuedSynchronizer(directive());
                }),
                () -> {
                    fdv1Builds.incrementAndGet();
                    return new QueuedSynchronizer(
                            SourceResult.changeSet(full(false), true).withFdv1FallbackTtlMillis(300L));
                },
                new RecordingSink(), 10_000, NO_BASIS));

        assertTrue(fdv2Retried.await(5, TimeUnit.SECONDS));
        assertEquals(1, fdv1Builds.get());
    }

    @Test
    public void aParkedFDv1FallbackRestartsWhenItUnparks() throws Exception {
        AtomicLong fdv1Builds = new AtomicLong();
        CountDownLatch restarted = new CountDownLatch(1);
        RecordingSink sink = new RecordingSink();
        FDv2DataSource<String> dataSource = new FDv2DataSource<>(CONTEXT, none(), none(),
                Collections.<SourceFactory<Synchronizer<String>>>singletonList(
                        () -> new QueuedSynchronizer(directive())),
                () -> {
                    if (fdv1Builds.incrementAndGet() == 1) {
                        return new QueuedSynchronizer(unexpected("FDv1 HTTP 401"));
                    }
                    restarted.countDown();
                    return new QueuedSynchronizer(result(full(false)));
                },
                sink, executor, FAILURES, LOGGER, 120_000, 10_000, 300_000,
                /* parkInitialDelayMillis= */ 100, 1_000, 10, FDv2DataSource.DEFAULT_FDV1_FALLBACK_TTL_MILLIS,
                NO_BASIS);
        start(dataSource);

        assertTrue(restarted.await(5, TimeUnit.SECONDS));
        assertEquals(ChangeSetType.Full, sink.applied.poll(5, TimeUnit.SECONDS));
    }
}
