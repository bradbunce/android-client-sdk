package com.launchdarkly.sdk.clientcore;

import static com.launchdarkly.sdk.clientcore.FDv2ServerHeadersTest.CODEC;
import static com.launchdarkly.sdk.clientcore.FDv2ServerHeadersTest.FAILURES;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.fdv2.Selector;
import com.launchdarkly.sdk.fdv2.SourceSignal;
import com.launchdarkly.sdk.internal.http.HttpProperties;
import com.launchdarkly.testhelpers.httptest.Handler;
import com.launchdarkly.testhelpers.httptest.Handlers;
import com.launchdarkly.testhelpers.httptest.HttpServer;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;

import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** A failure's {@code Retry-After}, which can lengthen a retry or a park (DATASYSTEM 1.2.12.5, 1.2.15.1). */
public class RetryAfterTest {
    @Rule
    public Timeout globalTimeout = Timeout.seconds(15);

    private static final LDContext CONTEXT = LDContext.create("context-key");
    private static final LDLogger LOGGER = LDLogger.none();

    private static HttpProperties http() {
        return new HttpProperties(10_000, new HashMap<String, String>(), null, null, null, null, 10_000, null, null);
    }

    private static DefaultFDv2Requestor requestor(HttpServer server) {
        return new DefaultFDv2Requestor(CONTEXT, server.getUri(), "/poll", "/poll", http(), false, false, null, LOGGER);
    }

    private static String httpDate(long millis) {
        SimpleDateFormat format = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("GMT"));
        return format.format(new Date(millis));
    }

    @Test
    public void parsesSecondsAndHttpDates() {
        long now = 1_700_000_000_000L;
        assertEquals(Long.valueOf(120_000), RetryAfter.parseMillis("120", now));
        assertEquals(Long.valueOf(0), RetryAfter.parseMillis(" 0 ", now));
        assertEquals(Long.valueOf(30_000), RetryAfter.parseMillis(httpDate(now + 30_000), now));
        assertEquals(Long.valueOf(0), RetryAfter.parseMillis(httpDate(now - 30_000), now));
        assertNull(RetryAfter.parseMillis(null, now));
        assertNull(RetryAfter.parseMillis("", now));
        assertNull(RetryAfter.parseMillis("-1", now));
        assertNull(RetryAfter.parseMillis("later", now));
    }

    @Test
    public void lengthensButNeverShortensADelay() {
        assertEquals(1_000, RetryAfter.atLeast(1_000, null));
        assertEquals(1_000, RetryAfter.atLeast(1_000, 500L));
        assertEquals(5_000, RetryAfter.atLeast(1_000, 5_000L));
        assertEquals(RetryAfter.MAX_SERVER_DIRECTED_DELAY_MILLIS,
                RetryAfter.atLeast(1_000, RetryAfter.MAX_SERVER_DIRECTED_DELAY_MILLIS * 2));
    }

    @Test
    public void failedPollCarriesRetryAfter() throws Exception {
        Handler handler = Handlers.all(Handlers.status(503), Handlers.header(RetryAfter.HEADER, "120"));
        try (HttpServer server = HttpServer.start(handler);
             DefaultFDv2Requestor requestor = requestor(server)) {
            SourceResult<String> result = FDv2Polling.doPoll(requestor, CODEC, FAILURES, LOGGER, Selector.EMPTY, false);

            assertEquals(SourceSignal.INTERRUPTED, result.getStatus().getState());
            assertEquals(Long.valueOf(120_000), result.getRetryAfterMillis());
        }
    }

    @Test
    public void pollingSynchronizerWaitsForRetryAfterBeforeItsNextPoll() throws Exception {
        Handler handler = Handlers.all(Handlers.status(503), Handlers.header(RetryAfter.HEADER, "1"));
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        try (HttpServer server = HttpServer.start(handler)) {
            // Polls every 50 ms, unless a Retry-After says to wait longer.
            FDv2PollingSynchronizer<String> sync = new FDv2PollingSynchronizer<>(requestor(server),
                    () -> Selector.EMPTY, executor, 0, 50, CODEC, FAILURES, LOGGER);
            try {
                SourceResult<String> first = sync.next().get(5, TimeUnit.SECONDS);
                assertEquals(Long.valueOf(1_000), first.getRetryAfterMillis());
                server.getRecorder().requireRequest();

                // No poll for the next second; then the next one comes.
                server.getRecorder().requireNoRequests(700, TimeUnit.MILLISECONDS);
                server.getRecorder().requireRequest();
            } finally {
                sync.close();
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void fdv1FetcherPassesRetryAfterToTheResult() throws Exception {
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        FDv1Fetcher fetcher = new FDv1Fetcher() {
            @Override
            public void fetch(Callback callback) {
                callback.onError(FAILURES.invalidResponseCode("failed", null, 503, true), 2_000L);
            }

            @Override
            public void close() {
            }
        };
        FDv1PollingSynchronizer<String> sync = new FDv1PollingSynchronizer<>(fetcher, executor, 0, 60_000, CODEC,
                FAILURES, LOGGER);
        try {
            SourceResult<String> result = sync.next().get(5, TimeUnit.SECONDS);
            assertEquals(SourceSignal.INTERRUPTED, result.getStatus().getState());
            assertEquals(Long.valueOf(2_000), result.getRetryAfterMillis());
        } finally {
            sync.close();
            executor.shutdownNow();
        }
    }

    @Test
    public void streamWaitsForRetryAfterBeforeReconnecting() throws Exception {
        Handler handler = Handlers.all(Handlers.status(503), Handlers.header(RetryAfter.HEADER, "1"));
        ScheduledExecutorService executor = Executors.newScheduledThreadPool(2);
        try (HttpServer server = HttpServer.start(handler)) {
            // Reconnects after 10 ms, unless a Retry-After says to wait longer.
            FDv2StreamingSynchronizer<String> sync = new FDv2StreamingSynchronizer<>(CONTEXT, () -> Selector.EMPTY,
                    server.getUri(), "/stream", null, 10, FDv2StreamingSynchronizer.RESET_THRESHOLD_MILLIS, false,
                    false, http(), executor, executor, CODEC, FAILURES, LOGGER, null);
            try {
                SourceResult<String> first = sync.next().get(5, TimeUnit.SECONDS);
                assertEquals(SourceSignal.INTERRUPTED, first.getStatus().getState());
                assertEquals(Long.valueOf(1_000), first.getRetryAfterMillis());
                server.getRecorder().requireRequest();

                // No reconnect for the next second; then it reconnects.
                server.getRecorder().requireNoRequests(700, TimeUnit.MILLISECONDS);
                server.getRecorder().requireRequest();
            } finally {
                sync.close();
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void parkLastsAtLeastTheRetryAfter() throws Exception {
        ScheduledExecutorService executor = Executors.newScheduledThreadPool(2);
        AtomicLong firstBuild = new AtomicLong();
        AtomicLong secondBuild = new AtomicLong();
        CountDownLatch rebuilt = new CountDownLatch(1);

        // The first instance fails for good with a 1 second Retry-After, far longer than the 10 ms park.
        SourceFactory<Synchronizer<String>> factory = () -> {
            if (firstBuild.compareAndSet(0, System.nanoTime())) {
                return new FDv2ServerHeadersTest.QueuedSynchronizer(SourceResult.<String>status(
                        SourceResult.Status.terminalError(new Exception("401")), false).withRetryAfterMillis(1_000L));
            }
            if (secondBuild.compareAndSet(0, System.nanoTime())) {
                rebuilt.countDown();
            }
            return new FDv2ServerHeadersTest.QueuedSynchronizer();
        };
        FDv2DataSource<String> dataSource = new FDv2DataSource<>(CONTEXT,
                Collections.<SourceFactory<Initializer<String>>>emptyList(),
                Collections.<SourceFactory<Initializer<String>>>emptyList(),
                Collections.singletonList(factory), null, new FDv2ServerHeadersTest.NullSink(), executor, FAILURES,
                LOGGER, 120_000, 300_000, /* parkInitialDelayMillis= */ 10, 1_000, 10,
                FDv2DataSource.DEFAULT_FDV1_FALLBACK_TTL_MILLIS);
        try {
            dataSource.start(new ResultCallback<Boolean>() {
                @Override
                public void onSuccess(Boolean result) {
                }

                @Override
                public void onError(Throwable error) {
                }
            });

            assertTrue(rebuilt.await(5, TimeUnit.SECONDS));
            long parkedMillis = TimeUnit.NANOSECONDS.toMillis(secondBuild.get() - firstBuild.get());
            assertTrue("parked for " + parkedMillis + " ms", parkedMillis >= 950);
        } finally {
            dataSource.stop(new ResultCallback<Void>() {
                @Override
                public void onSuccess(Void result) {
                }

                @Override
                public void onError(Throwable error) {
                }
            });
            executor.shutdownNow();
        }
    }
}
