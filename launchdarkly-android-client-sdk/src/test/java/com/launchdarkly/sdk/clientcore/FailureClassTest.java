package com.launchdarkly.sdk.clientcore;

import static com.launchdarkly.sdk.clientcore.FDv2ServerHeadersTest.CODEC;
import static com.launchdarkly.sdk.clientcore.FDv2ServerHeadersTest.FAILURES;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.fdv2.Selector;
import com.launchdarkly.sdk.fdv2.SourceSignal;
import com.launchdarkly.sdk.internal.http.HttpProperties;
import com.launchdarkly.testhelpers.httptest.Handlers;
import com.launchdarkly.testhelpers.httptest.HttpServer;
import com.launchdarkly.testhelpers.httptest.ServerTLSConfiguration;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;

import java.io.IOException;
import java.net.ConnectException;
import java.security.cert.CertificateException;
import java.util.HashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;

/**
 * The RETRY spec's failure classes, as java-sdk-internal implements them: a certificate failure is unexpected,
 * so it ends a synchronizer to be parked, while any other network failure is normal and retried at the normal
 * pace.
 */
public class FailureClassTest {
    @Rule
    public Timeout globalTimeout = Timeout.seconds(10);

    private static final LDContext CONTEXT = LDContext.create("context-key");
    private static final LDLogger LOGGER = LDLogger.none();

    private static HttpProperties http() {
        return new HttpProperties(10_000, new HashMap<String, String>(), null, null, null, null, 10_000, null, null);
    }

    /** A requestor whose every poll fails with the given exception. */
    private static FDv2Requestor failingRequestor(final Throwable failure) {
        return new FDv2Requestor() {
            @Override
            public Future<FDv2PayloadResponse> poll(Selector selector) {
                AwaitFuture<FDv2PayloadResponse> f = new AwaitFuture<>();
                f.setException(failure);
                return f;
            }

            @Override
            public void close() {
            }
        };
    }

    @Test
    public void httpStatusesKeepTheirClasses() {
        for (int code : new int[] {400, 408, 429, 500, 502, 503, 504}) {
            assertTrue(String.valueOf(code), HttpStatusCodes.isHttpErrorRecoverable(code));
        }
        for (int code : new int[] {401, 403, 404, 405, 413}) {
            assertFalse(String.valueOf(code), HttpStatusCodes.isHttpErrorRecoverable(code));
        }
    }

    @Test
    public void certificateFailuresAreUnexpected() {
        assertFalse(HttpStatusCodes.isTransportFailureRecoverable(new SSLPeerUnverifiedException("unverified")));
        SSLHandshakeException untrusted = new SSLHandshakeException("handshake");
        untrusted.initCause(new CertificateException("untrusted"));
        assertFalse(HttpStatusCodes.isTransportFailureRecoverable(untrusted));
        assertFalse(HttpStatusCodes.isTransportFailureRecoverable(
                new IOException("wrapped", new CertificateException("expired"))));
        // A handshake failure with no certificate cause, such as a protocol mismatch, stays normal, as in
        // java-sdk-internal and the desktop SDK.
        assertTrue(HttpStatusCodes.isTransportFailureRecoverable(new SSLHandshakeException("no shared cipher")));
        assertTrue(HttpStatusCodes.isTransportFailureRecoverable(new ConnectException("refused")));
        assertTrue(HttpStatusCodes.isTransportFailureRecoverable(new IOException("reset")));
    }

    @Test
    public void pollingSynchronizerEndsOnACertificateFailureButNotOnOtherNetworkFailures() {
        SourceResult<String> certificate = FDv2Polling.doPoll(failingRequestor(new SSLPeerUnverifiedException("unverified")),
                CODEC, FAILURES, LOGGER, Selector.EMPTY, false);
        assertEquals(SourceSignal.TERMINAL_ERROR, certificate.getStatus().getState());

        SourceResult<String> network = FDv2Polling.doPoll(failingRequestor(new ConnectException("refused")),
                CODEC, FAILURES, LOGGER, Selector.EMPTY, false);
        assertEquals(SourceSignal.INTERRUPTED, network.getStatus().getState());
    }

    @Test
    public void realCertificateFailureEndsAPoll() throws Exception {
        try (HttpServer server = HttpServer.startSecure(ServerTLSConfiguration.makeSelfSignedCertificate(),
                Handlers.status(200));
             DefaultFDv2Requestor requestor = new DefaultFDv2Requestor(CONTEXT, server.getUri(), "/poll", "/poll",
                     http(), false, false, null, LOGGER)) {
            SourceResult<String> result = FDv2Polling.doPoll(requestor, CODEC, FAILURES, LOGGER, Selector.EMPTY, false);

            assertEquals(SourceSignal.TERMINAL_ERROR, result.getStatus().getState());
        }
    }

    @Test
    public void fdv1SynchronizerEndsOnACertificateFailure() throws Exception {
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        FDv1Fetcher fetcher = new FDv1Fetcher() {
            @Override
            public void fetch(Callback callback) {
                callback.onError(new SSLPeerUnverifiedException("unverified"));
            }

            @Override
            public void close() {
            }
        };
        FDv1PollingSynchronizer<String> sync = new FDv1PollingSynchronizer<>(fetcher, executor, 0, 10, CODEC,
                FAILURES, LOGGER);
        try {
            SourceResult<String> result = sync.next().get(5, TimeUnit.SECONDS);
            assertEquals(SourceSignal.TERMINAL_ERROR, result.getStatus().getState());
        } finally {
            sync.close();
            executor.shutdownNow();
        }
    }

    @Test
    public void streamEndsOnACertificateFailure() throws Exception {
        ScheduledExecutorService executor = Executors.newScheduledThreadPool(2);
        try (HttpServer server = HttpServer.startSecure(ServerTLSConfiguration.makeSelfSignedCertificate(),
                Handlers.status(200))) {
            FDv2StreamingSynchronizer<String> sync = new FDv2StreamingSynchronizer<>(CONTEXT, () -> Selector.EMPTY,
                    server.getUri(), "/stream", null, 10, FDv2StreamingSynchronizer.RESET_THRESHOLD_MILLIS, false,
                    false, http(), executor, executor, CODEC, FAILURES, LOGGER, null);
            try {
                SourceResult<String> result = sync.next().get(5, TimeUnit.SECONDS);
                assertEquals(SourceSignal.TERMINAL_ERROR, result.getStatus().getState());

                // It stays ended: no reconnects are attempted.
                assertEquals(SourceSignal.TERMINAL_ERROR, sync.next().get(1, TimeUnit.SECONDS).getStatus().getState());
            } finally {
                sync.close();
            }
        } finally {
            executor.shutdownNow();
        }
    }
}
