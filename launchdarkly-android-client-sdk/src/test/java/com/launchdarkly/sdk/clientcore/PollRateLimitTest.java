package com.launchdarkly.sdk.clientcore;

import static com.launchdarkly.sdk.clientcore.FDv2ServerHeadersTest.CODEC;
import static com.launchdarkly.sdk.clientcore.FDv2ServerHeadersTest.FAILURES;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.fdv2.Selector;
import com.launchdarkly.sdk.internal.http.HttpProperties;
import com.launchdarkly.testhelpers.httptest.Handlers;
import com.launchdarkly.testhelpers.httptest.HttpServer;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;

import java.util.HashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Poll rate limiting across an SDK's polling sources (CONNMODE 3.1.1). */
public class PollRateLimitTest {
    @Rule
    public Timeout globalTimeout = Timeout.seconds(15);

    private static final LDContext CONTEXT = LDContext.create("context-key");
    private static final LDLogger LOGGER = LDLogger.none();

    private final ScheduledExecutorService executor = Executors.newScheduledThreadPool(2);

    @After
    public void tearDown() {
        executor.shutdownNow();
    }

    private static HttpProperties http() {
        return new HttpProperties(10_000, new HashMap<String, String>(), null, null, null, null, 10_000, null, null);
    }

    private static DefaultFDv2Requestor requestor(HttpServer server) {
        return new DefaultFDv2Requestor(CONTEXT, server.getUri(), "/poll", "/poll", http(), false, false, null, LOGGER);
    }

    private FDv2PollingSynchronizer<String> synchronizer(HttpServer server, long intervalMillis,
                                                         PollTimes.ForContext pollTime) {
        return new FDv2PollingSynchronizer<>(requestor(server), () -> Selector.EMPTY, executor, 0, intervalMillis,
                CODEC, FAILURES, LOGGER, pollTime);
    }

    @Test
    public void theWaitIsWhatIsLeftOfTheInterval() {
        PollTimes.ForContext pollTime = new PollTimes().forContext(CONTEXT);
        assertNull(pollTime.lastPollMillis());
        assertEquals(0, pollTime.delayBeforePollMillis(10_000, 50_000));

        pollTime.record(50_000);
        assertEquals(Long.valueOf(50_000), pollTime.lastPollMillis());
        assertEquals(9_000, pollTime.delayBeforePollMillis(10_000, 51_000));
        assertEquals(0, pollTime.delayBeforePollMillis(10_000, 60_000));
        assertEquals(0, pollTime.delayBeforePollMillis(10_000, 90_000));
        // A clock that went backwards never makes the wait longer than one interval.
        assertEquals(10_000, pollTime.delayBeforePollMillis(10_000, 20_000));
    }

    @Test
    public void contextsAreToldApartByAllTheirAttributes() {
        PollTimes pollTimes = new PollTimes();
        pollTimes.forContext(CONTEXT).record(1_000);

        assertEquals(Long.valueOf(1_000), pollTimes.forContext(LDContext.create("context-key")).lastPollMillis());
        assertNull(pollTimes.forContext(LDContext.create("other-key")).lastPollMillis());
        assertNull(pollTimes.forContext(
                LDContext.builder("context-key").set("plan", "pro").build()).lastPollMillis());
    }

    @Test
    public void aSynchronizerWaitsAfterARecentPollForTheContext() throws Exception {
        try (HttpServer server = HttpServer.start(Handlers.status(503))) {
            PollTimes.ForContext pollTime = new PollTimes().forContext(CONTEXT);
            pollTime.record(System.currentTimeMillis());
            FDv2PollingSynchronizer<String> sync = synchronizer(server, 700, pollTime);
            try {
                server.getRecorder().requireNoRequests(400, TimeUnit.MILLISECONDS);
                server.getRecorder().requireRequest();
            } finally {
                sync.close();
            }
        }
    }

    @Test
    public void aPollByTheInitializerRateLimitsTheSynchronizer() throws Exception {
        try (HttpServer server = HttpServer.start(Handlers.status(503))) {
            PollTimes.ForContext pollTime = new PollTimes().forContext(CONTEXT);
            FDv2PollingInitializer<String> init = new FDv2PollingInitializer<>(requestor(server),
                    () -> Selector.EMPTY, executor, CODEC, FAILURES, LOGGER, pollTime);
            init.run().get(5, TimeUnit.SECONDS);
            init.close();
            server.getRecorder().requireRequest();
            assertTrue(pollTime.lastPollMillis() != null);

            FDv2PollingSynchronizer<String> sync = synchronizer(server, 700, pollTime);
            try {
                server.getRecorder().requireNoRequests(400, TimeUnit.MILLISECONDS);
                server.getRecorder().requireRequest();
            } finally {
                sync.close();
            }
        }
    }

    @Test
    public void withoutPollTimesTheFirstPollIsImmediate() throws Exception {
        try (HttpServer server = HttpServer.start(Handlers.status(503))) {
            FDv2PollingSynchronizer<String> sync = synchronizer(server, 60_000, null);
            try {
                server.getRecorder().requireRequest();
            } finally {
                sync.close();
            }
        }
    }

    @Test
    public void anOldPollDoesNotDelayTheFirstPoll() throws Exception {
        try (HttpServer server = HttpServer.start(Handlers.status(503))) {
            PollTimes.ForContext pollTime = new PollTimes().forContext(CONTEXT);
            pollTime.record(System.currentTimeMillis() - 120_000);
            FDv2PollingSynchronizer<String> sync = synchronizer(server, 60_000, pollTime);
            try {
                server.getRecorder().requireRequest();
            } finally {
                sync.close();
            }
        }
    }
}
