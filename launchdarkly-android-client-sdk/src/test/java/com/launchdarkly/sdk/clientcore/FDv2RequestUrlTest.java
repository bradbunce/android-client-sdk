package com.launchdarkly.sdk.clientcore;

import static com.launchdarkly.sdk.clientcore.FDv2ServerHeadersTest.CODEC;
import static com.launchdarkly.sdk.clientcore.FDv2ServerHeadersTest.FAILURES;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.fdv2.Selector;
import com.launchdarkly.sdk.internal.http.HeadersTransformer;
import com.launchdarkly.sdk.internal.http.HttpProperties;
import com.launchdarkly.testhelpers.httptest.Handlers;
import com.launchdarkly.testhelpers.httptest.HttpServer;
import com.launchdarkly.testhelpers.httptest.RequestInfo;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;

import java.util.HashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** FDv2 request URIs and headers: the secure mode hash (CSFDV2 3.2.3) and a header transform on every request. */
public class FDv2RequestUrlTest {
    @Rule
    public Timeout globalTimeout = Timeout.seconds(10);

    private static final LDContext CONTEXT = LDContext.create("context-key");
    private static final LDLogger LOGGER = LDLogger.none();

    private static HttpProperties http(HeadersTransformer transformer) {
        return new HttpProperties(10_000, new HashMap<String, String>(), transformer, null, null, null, 10_000,
                null, null);
    }

    private static DefaultFDv2Requestor requestor(HttpServer server, boolean usePost, String hash,
                                                  HeadersTransformer transformer) {
        return new DefaultFDv2Requestor(CONTEXT, server.getUri(), "/poll", "/poll", http(transformer), usePost,
                false, null, hash, LOGGER);
    }

    private static String queryParam(RequestInfo request, String name) {
        String query = request.getQuery();
        if (query == null) {
            return null;
        }
        if (query.startsWith("?")) {
            query = query.substring(1);
        }
        for (String pair : query.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv[0].equals(name)) {
                return kv.length > 1 ? kv[1] : "";
            }
        }
        return null;
    }

    @Test
    public void pollSendsTheSecureModeHash() throws Exception {
        for (boolean usePost : new boolean[] {false, true}) {
            try (HttpServer server = HttpServer.start(Handlers.status(503));
                 DefaultFDv2Requestor requestor = requestor(server, usePost, "abc123", null)) {
                requestor.poll(Selector.EMPTY).get(5, TimeUnit.SECONDS);

                assertEquals("abc123", queryParam(server.getRecorder().requireRequest(), "h"));
            }
        }
    }

    @Test
    public void pollSendsNoHashWithoutSecureMode() throws Exception {
        try (HttpServer server = HttpServer.start(Handlers.status(503));
             DefaultFDv2Requestor requestor = requestor(server, false, null, null)) {
            requestor.poll(Selector.EMPTY).get(5, TimeUnit.SECONDS);

            assertNull(queryParam(server.getRecorder().requireRequest(), "h"));
        }
    }

    @Test
    public void headerTransformRunsForEveryPoll() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HeadersTransformer transformer = headers -> headers.put("X-Poll", String.valueOf(calls.incrementAndGet()));
        try (HttpServer server = HttpServer.start(Handlers.status(503));
             DefaultFDv2Requestor requestor = requestor(server, false, null, transformer)) {
            requestor.poll(Selector.EMPTY).get(5, TimeUnit.SECONDS);
            requestor.poll(Selector.EMPTY).get(5, TimeUnit.SECONDS);

            String first = server.getRecorder().requireRequest().getHeader("X-Poll");
            String second = server.getRecorder().requireRequest().getHeader("X-Poll");
            // Each poll ran the transform again, rather than reusing headers built once.
            assertEquals(Integer.parseInt(first) + 1, Integer.parseInt(second));
        }
    }

    @Test
    public void streamSendsTheSecureModeHash() throws Exception {
        ScheduledExecutorService executor = Executors.newScheduledThreadPool(2);
        try (HttpServer server = HttpServer.start(Handlers.status(503))) {
            FDv2StreamingSynchronizer<String> sync = new FDv2StreamingSynchronizer<>(CONTEXT, () -> Selector.EMPTY,
                    server.getUri(), "/stream", null, 10, FDv2StreamingSynchronizer.RESET_THRESHOLD_MILLIS, false,
                    false, "abc123", http(null), executor, executor, CODEC, FAILURES, LOGGER, null);
            try {
                sync.next().get(5, TimeUnit.SECONDS);

                assertEquals("abc123", queryParam(server.getRecorder().requireRequest(), "h"));
            } finally {
                sync.close();
            }
        } finally {
            executor.shutdownNow();
        }
    }
}
