package com.launchdarkly.sdk.clientcore;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.fdv2.ChangeSet;
import com.launchdarkly.sdk.fdv2.ChangeSetType;
import com.launchdarkly.sdk.fdv2.Selector;
import com.launchdarkly.sdk.fdv2.SourceResultType;
import com.launchdarkly.sdk.internal.http.HttpProperties;
import com.launchdarkly.testhelpers.httptest.Handler;
import com.launchdarkly.testhelpers.httptest.Handlers;
import com.launchdarkly.testhelpers.httptest.HttpServer;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The server's {@code x-ld-envid} and {@code x-ld-fd-fallback-ttl} headers, from the requestor through to the
 * data source (CSFDV2 8.3).
 */
public class FDv2ServerHeadersTest {
    @Rule
    public Timeout globalTimeout = Timeout.seconds(10);

    private static final LDContext CONTEXT = LDContext.create("context-key");
    private static final LDLogger LOGGER = LDLogger.none();

    private static final String FULL_PAYLOAD = "{\"events\": [" +
            "{\"event\": \"server-intent\", \"data\": {\"payloads\": [{\"id\": \"p1\", \"target\": 1, \"intentCode\": \"xfer-full\", \"reason\": \"\"}]}}," +
            "{\"event\": \"put-object\", \"data\": {\"version\": 1, \"kind\": \"flag-eval\", \"key\": \"f1\", \"object\": {\"value\": true}}}," +
            "{\"event\": \"payload-transferred\", \"data\": {\"state\": \"(p:p1:1)\", \"version\": 1}}" +
            "]}";

    /** Flags as their JSON, so these tests need no flag model. */
    static final FlagCodec<String> CODEC = new FlagCodec<String>() {
        @Override
        public String fromPut(String key, String objectJson) {
            return objectJson;
        }

        @Override
        public String deleted(String key, int version) {
            return "deleted";
        }

        @Override
        public Map<String, String> fromFDv1Flags(String json) {
            return Collections.singletonMap("fdv1", json);
        }
    };

    static final SourceFailures FAILURES = new SourceFailures() {
        @Override
        public Exception failure(String message, Throwable cause, Kind kind) {
            return new Exception(message, cause);
        }

        @Override
        public Exception invalidResponseCode(String message, Throwable cause, int responseCode, boolean retryable) {
            return new StatusFailure(message, responseCode);
        }

        @Override
        public int responseCodeOf(Throwable failure) {
            return failure instanceof StatusFailure ? ((StatusFailure) failure).code : -1;
        }
    };

    static final class StatusFailure extends Exception {
        final int code;

        StatusFailure(String message, int code) {
            super(message);
            this.code = code;
        }
    }

    private static DefaultFDv2Requestor requestor(HttpServer server) {
        HttpProperties http = new HttpProperties(10_000, new HashMap<String, String>(), null, null, null, null,
                10_000, null, null);
        return new DefaultFDv2Requestor(CONTEXT, server.getUri(), "/poll", "/poll", http, false, false, null, LOGGER);
    }

    @Test
    public void fallbackTtlHeaderIsReadAsWholeSecondsUpToOneHour() {
        assertEquals(Long.valueOf(30_000), HeaderConstants.parseFDv1FallbackTtlMillis("30"));
        assertEquals(Long.valueOf(3_600_000), HeaderConstants.parseFDv1FallbackTtlMillis(" 3600 "));
        assertNull(HeaderConstants.parseFDv1FallbackTtlMillis(null));
        assertNull(HeaderConstants.parseFDv1FallbackTtlMillis("0"));
        assertNull(HeaderConstants.parseFDv1FallbackTtlMillis("-5"));
        assertNull(HeaderConstants.parseFDv1FallbackTtlMillis("3601"));
        assertNull(HeaderConstants.parseFDv1FallbackTtlMillis("1.5"));
        assertNull(HeaderConstants.parseFDv1FallbackTtlMillis("soon"));
    }

    @Test
    public void pollResultCarriesEnvironmentIdAndFallbackTtl() throws Exception {
        Handler handler = Handlers.all(
                Handlers.header(HeaderConstants.ENVIRONMENT_ID_HEADER, "env-1"),
                Handlers.header(HeaderConstants.FDV1_FALLBACK_HEADER, "true"),
                Handlers.header(HeaderConstants.FDV1_FALLBACK_TTL_HEADER, "120"),
                Handlers.bodyJson(FULL_PAYLOAD));
        try (HttpServer server = HttpServer.start(handler);
             DefaultFDv2Requestor requestor = requestor(server)) {
            SourceResult<String> result = FDv2Polling.doPoll(requestor, CODEC, FAILURES, LOGGER, Selector.EMPTY, false);

            assertEquals(SourceResultType.CHANGE_SET, result.getResultType());
            assertEquals("env-1", result.getChangeSet().getEnvironmentId());
            assertTrue(result.isFdv1Fallback());
            assertEquals(Long.valueOf(120_000), result.getFdv1FallbackTtlMillis());
        }
    }

    @Test
    public void failedPollCarriesFallbackTtl() throws Exception {
        Handler handler = Handlers.all(
                Handlers.status(503),
                Handlers.header(HeaderConstants.FDV1_FALLBACK_HEADER, "true"),
                Handlers.header(HeaderConstants.FDV1_FALLBACK_TTL_HEADER, "60"));
        try (HttpServer server = HttpServer.start(handler);
             DefaultFDv2Requestor requestor = requestor(server)) {
            SourceResult<String> result = FDv2Polling.doPoll(requestor, CODEC, FAILURES, LOGGER, Selector.EMPTY, false);

            assertEquals(SourceResultType.STATUS, result.getResultType());
            assertTrue(result.isFdv1Fallback());
            assertEquals(Long.valueOf(60_000), result.getFdv1FallbackTtlMillis());
        }
    }

    @Test
    public void notModifiedCarriesEnvironmentId() throws Exception {
        Handler handler = Handlers.all(
                Handlers.status(304),
                Handlers.header(HeaderConstants.ENVIRONMENT_ID_HEADER, "env-2"));
        try (HttpServer server = HttpServer.start(handler);
             DefaultFDv2Requestor requestor = requestor(server)) {
            SourceResult<String> result = FDv2Polling.doPoll(requestor, CODEC, FAILURES, LOGGER, Selector.EMPTY, false);

            assertEquals(ChangeSetType.None, result.getChangeSet().getType());
            assertEquals("env-2", result.getChangeSet().getEnvironmentId());
        }
    }

    @Test
    public void fallbackTtlIsIgnoredWithoutTheDirective() throws Exception {
        Handler handler = Handlers.all(
                Handlers.header(HeaderConstants.FDV1_FALLBACK_TTL_HEADER, "120"),
                Handlers.bodyJson(FULL_PAYLOAD));
        try (HttpServer server = HttpServer.start(handler);
             DefaultFDv2Requestor requestor = requestor(server)) {
            SourceResult<String> result = FDv2Polling.doPoll(requestor, CODEC, FAILURES, LOGGER, Selector.EMPTY, false);

            assertNull(result.getFdv1FallbackTtlMillis());
        }
    }

    @Test
    public void fdv1FetcherPassesEnvironmentIdToTheChangeSet() throws Exception {
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        FDv1Fetcher fetcher = new FDv1Fetcher() {
            @Override
            public void fetch(Callback callback) {
                callback.onSuccess("{}", "env-3");
            }

            @Override
            public void close() {
            }
        };
        FDv1PollingSynchronizer<String> sync = new FDv1PollingSynchronizer<>(fetcher, executor, 0, 60_000, CODEC,
                FAILURES, LOGGER);
        try {
            SourceResult<String> result = sync.next().get(5, TimeUnit.SECONDS);
            assertEquals("env-3", result.getChangeSet().getEnvironmentId());
        } finally {
            sync.close();
            executor.shutdownNow();
        }
    }

    @Test
    public void dataSourceUsesTheServersFallbackTtl() throws Exception {
        ScheduledExecutorService executor = Executors.newScheduledThreadPool(2);
        CountDownLatch fdv2Restarted = new CountDownLatch(2);
        ChangeSet<Map<String, String>> data = new ChangeSet<>(ChangeSetType.Full, Selector.make(1, "s"),
                Collections.singletonMap("f1", "{}"), null, true);

        // The FDv2 synchronizer sends a fallback directive with a 1 second TTL, much less than the default hour.
        SourceFactory<Synchronizer<String>> fdv2 = () -> {
            fdv2Restarted.countDown();
            return new QueuedSynchronizer(SourceResult.changeSet(data, true).withFdv1FallbackTtlMillis(1_000L));
        };
        SourceFactory<Synchronizer<String>> fdv1 = () -> new QueuedSynchronizer(SourceResult.changeSet(data, false));

        FDv2DataSource<String> dataSource = new FDv2DataSource<>(CONTEXT,
                Collections.<SourceFactory<Initializer<String>>>emptyList(),
                Collections.<SourceFactory<Initializer<String>>>emptyList(),
                Collections.singletonList(fdv2), fdv1, new NullSink(), executor, FAILURES, LOGGER,
                120_000, 300_000, 300_000, 3_600_000, 10, FDv2DataSource.DEFAULT_FDV1_FALLBACK_TTL_MILLIS);
        try {
            dataSource.start(new ResultCallback<Boolean>() {
                @Override
                public void onSuccess(Boolean result) {
                }

                @Override
                public void onError(Throwable error) {
                }
            });

            // FDv2 is tried again once the server's TTL ends, not after the default.
            assertTrue(fdv2Restarted.await(5, TimeUnit.SECONDS));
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

    /** Delivers its results in order, then waits until it is closed. */
    static final class QueuedSynchronizer implements Synchronizer<String> {
        private final AsyncQueue<SourceResult<String>> results = new AsyncQueue<>();
        private final AwaitFuture<SourceResult<String>> closed = new AwaitFuture<>();

        @SafeVarargs
        QueuedSynchronizer(SourceResult<String>... results) {
            for (SourceResult<String> r : results) {
                this.results.put(r);
            }
        }

        @Override
        public Future<SourceResult<String>> next() {
            return CoreFutures.anyOf(closed, results.take());
        }

        @Override
        public void close() throws IOException {
            closed.set(SourceResult.<String>status(SourceResult.Status.shutdown(), false));
        }
    }

    static final class NullSink implements FDv2DataSourceSink<String> {
        @Override
        public void apply(LDContext context, ChangeSet<Map<String, String>> changeSet) {
        }

        @Override
        public void setStatus(State state, Throwable failure) {
        }
    }
}
