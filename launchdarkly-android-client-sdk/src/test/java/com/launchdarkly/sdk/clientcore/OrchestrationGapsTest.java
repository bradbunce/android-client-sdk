package com.launchdarkly.sdk.clientcore;

import static com.launchdarkly.sdk.clientcore.FDv2ServerHeadersTest.FAILURES;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.clientcore.FDv2ServerHeadersTest.QueuedSynchronizer;
import com.launchdarkly.sdk.fdv2.ChangeSet;
import com.launchdarkly.sdk.fdv2.ChangeSetType;
import com.launchdarkly.sdk.fdv2.Selector;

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
import java.util.concurrent.CountDownLatch;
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

    private FDv2DataSource<String> dataSource(List<SourceFactory<Initializer<String>>> initializers,
                                              List<SourceFactory<Synchronizer<String>>> synchronizers,
                                              long fallbackNotValidMillis) {
        return new FDv2DataSource<>(CONTEXT, Collections.<SourceFactory<Initializer<String>>>emptyList(),
                initializers, synchronizers, null, new FDv2ServerHeadersTest.NullSink(), executor, FAILURES, LOGGER,
                120_000, fallbackNotValidMillis, 300_000, 60_000, 60_000, 10,
                FDv2DataSource.DEFAULT_FDV1_FALLBACK_TTL_MILLIS);
    }

    private void start(FDv2DataSource<String> dataSource) {
        started.add(dataSource);
        dataSource.start(new ResultCallback<Boolean>() {
            @Override
            public void onSuccess(Boolean result) {
            }

            @Override
            public void onError(Throwable error) {
            }
        });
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
}
