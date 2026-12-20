package com.launchdarkly.sdk.clientcore;

import static com.launchdarkly.sdk.clientcore.FDv2ServerHeadersTest.CODEC;
import static com.launchdarkly.sdk.clientcore.FDv2ServerHeadersTest.FAILURES;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.fdv2.Selector;
import com.launchdarkly.sdk.fdv2.SourceResultType;
import com.launchdarkly.sdk.fdv2.SourceSignal;
import com.launchdarkly.sdk.internal.http.HttpProperties;
import com.launchdarkly.testhelpers.httptest.Handler;
import com.launchdarkly.testhelpers.httptest.Handlers;
import com.launchdarkly.testhelpers.httptest.HttpServer;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;

import java.util.HashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The stream's reconnect ceiling, its content-type check and streaming as an initializer, as the desktop SDK
 * has them.
 */
public class StreamingGapsTest {
    @Rule
    public Timeout globalTimeout = Timeout.seconds(15);

    private static final LDContext CONTEXT = LDContext.create("context-key");
    private static final LDLogger LOGGER = LDLogger.none();

    private static final String FULL_PAYLOAD =
            "event: server-intent\ndata: {\"payloads\":[{\"id\":\"p1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"\"}]}";
    private static final String TRANSFERRED =
            "event: payload-transferred\ndata: {\"state\":\"(p:p1:100)\",\"version\":100}";

    private static HttpProperties http() {
        return new HttpProperties(10_000, new HashMap<String, String>(), null, null, null, null, 10_000, null, null);
    }

    private static Handler eventStream() {
        return Handlers.all(Handlers.SSE.start(), Handlers.SSE.event(FULL_PAYLOAD), Handlers.SSE.event(TRANSFERRED),
                Handlers.SSE.leaveOpen());
    }

    /** A stream that reconnects 10 ms after a failure. */
    private static FDv2StreamingSynchronizer<String> stream(HttpServer server, ScheduledExecutorService executor) {
        return new FDv2StreamingSynchronizer<>(CONTEXT, () -> Selector.EMPTY, server.getUri(), "/stream", null, 10,
                FDv2StreamingSynchronizer.RESET_THRESHOLD_MILLIS, false, false, http(), executor, executor, CODEC,
                FAILURES, LOGGER, null);
    }

    @Test
    public void reconnectBackoffIsCappedAtTheNormalCeiling() {
        // RETRY's normal ceiling, which every LaunchDarkly SDK ships; core used 5 minutes before.
        assertEquals(30_000, FDv2StreamingSynchronizer.MAX_RECONNECT_DELAY_MILLIS);
    }

    @Test
    public void aResponseThatIsNotAnEventStreamIsANormalFailureAndTheStreamReconnects() throws Exception {
        ScheduledExecutorService executor = Executors.newScheduledThreadPool(2);
        try (HttpServer server = HttpServer.start(Handlers.sequential(
                Handlers.bodyJson("{\"not\":\"a stream\"}"), eventStream()))) {
            FDv2StreamingSynchronizer<String> sync = stream(server, executor);
            try {
                SourceResult<String> first = sync.next().get(5, TimeUnit.SECONDS);
                assertEquals(SourceSignal.INTERRUPTED, first.getStatus().getState());
                assertEquals("Stream response was not an event stream", first.getStatus().getError().getMessage());

                SourceResult<String> second = sync.next().get(5, TimeUnit.SECONDS);
                assertEquals(SourceResultType.CHANGE_SET, second.getResultType());
            } finally {
                sync.close();
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void streamingInitializerReportsTheFirstPayloadAndClosesTheStream() throws Exception {
        ScheduledExecutorService executor = Executors.newScheduledThreadPool(2);
        try (HttpServer server = HttpServer.start(eventStream())) {
            FDv2StreamingSynchronizer<String> sync = stream(server, executor);
            FDv2StreamingInitializer<String> init = new FDv2StreamingInitializer<>(sync);
            try {
                SourceResult<String> result = init.run().get(5, TimeUnit.SECONDS);
                assertEquals(SourceResultType.CHANGE_SET, result.getResultType());

                // The stream is closed: it has nothing more to give.
                SourceResult<String> after = sync.next().get(5, TimeUnit.SECONDS);
                assertEquals(SourceSignal.SHUTDOWN, after.getStatus().getState());
            } finally {
                init.close();
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void streamingInitializerReportsAFailureWithoutReconnecting() throws Exception {
        ScheduledExecutorService executor = Executors.newScheduledThreadPool(2);
        try (HttpServer server = HttpServer.start(Handlers.status(503))) {
            FDv2StreamingInitializer<String> init = new FDv2StreamingInitializer<>(stream(server, executor));
            try {
                SourceResult<String> result = init.run().get(5, TimeUnit.SECONDS);
                assertEquals(SourceSignal.INTERRUPTED, result.getStatus().getState());

                // A synchronizer would reconnect after 10 ms; the initializer is done, so the next one runs.
                server.getRecorder().requireRequest();
                server.getRecorder().requireNoRequests(300, TimeUnit.MILLISECONDS);
            } finally {
                init.close();
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void closingTheInitializerEndsItsRunWithShutdown() throws Exception {
        ScheduledExecutorService executor = Executors.newScheduledThreadPool(2);
        // The server holds the connection open without sending a payload.
        try (HttpServer server = HttpServer.start(Handlers.all(Handlers.SSE.start(), Handlers.SSE.leaveOpen()))) {
            FDv2StreamingInitializer<String> init = new FDv2StreamingInitializer<>(stream(server, executor));
            java.util.concurrent.Future<SourceResult<String>> run = init.run();
            server.getRecorder().requireRequest();
            init.close();
            SourceResult<String> result = run.get(5, TimeUnit.SECONDS);
            assertEquals(SourceSignal.SHUTDOWN, result.getStatus().getState());
            assertTrue(run.isDone());
        } finally {
            executor.shutdownNow();
        }
    }
}
