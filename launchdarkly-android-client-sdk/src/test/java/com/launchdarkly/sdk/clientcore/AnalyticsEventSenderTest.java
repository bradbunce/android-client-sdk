package com.launchdarkly.sdk.clientcore;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.launchdarkly.sdk.android.LogCaptureRule;
import com.launchdarkly.sdk.internal.http.HttpProperties;
import com.launchdarkly.testhelpers.httptest.Handlers;
import com.launchdarkly.testhelpers.httptest.HttpServer;
import com.launchdarkly.testhelpers.httptest.RequestInfo;
import com.launchdarkly.testhelpers.httptest.ServerTLSConfiguration;

import org.junit.Rule;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Collections;

public class AnalyticsEventSenderTest {
    @Rule
    public LogCaptureRule logging = new LogCaptureRule();

    @Test
    public void certificateFailureTakesTheNormalBackoff() throws Exception {
        // The client does not trust a self-signed certificate, so the post fails in the TLS handshake.
        try (HttpServer server = HttpServer.startSecure(ServerTLSConfiguration.makeSelfSignedCertificate(),
                Handlers.status(202));
             AnalyticsEventSender sender = new AnalyticsEventSender(new HttpProperties(
                     2000, Collections.emptyMap(), null, null, null, null, 2000, null, null),
                     false, logging.logger)) {
            byte[] body = "[]".getBytes(StandardCharsets.UTF_8);

            AnalyticsEventSender.Result result = sender.sendBatch(
                    new EventLogFormat.Payload(body, body.length, 0), 0, "payload-id", server.getUri());

            assertFalse(result.success);
            assertEquals(0, result.status);
            assertFalse(result.unexpected);
        }
    }

    @Test
    public void postsToTheMobilePathByDefault() throws Exception {
        assertEquals(EventPaths.ANALYTICS_EVENTS_REQUEST_PATH, pathPostedTo(null));
    }

    @Test
    public void postsToTheGivenPath() throws Exception {
        assertEquals("/events/bulk/client-side-id", pathPostedTo("/events/bulk/client-side-id"));
    }

    private String pathPostedTo(String analyticsEventsPath) throws Exception {
        HttpProperties httpProperties = new HttpProperties(
                2000, Collections.emptyMap(), null, null, null, null, 2000, null, null);
        try (HttpServer server = HttpServer.start(Handlers.status(202));
             AnalyticsEventSender sender = analyticsEventsPath == null
                     ? new AnalyticsEventSender(httpProperties, false, logging.logger)
                     : new AnalyticsEventSender(httpProperties, analyticsEventsPath, false, logging.logger)) {
            byte[] body = "[]".getBytes(StandardCharsets.UTF_8);

            AnalyticsEventSender.Result result = sender.sendBatch(
                    new EventLogFormat.Payload(body, body.length, 0), 0, "payload-id", server.getUri());

            assertTrue(result.success);
            RequestInfo request = server.getRecorder().requireRequest();
            return request.getPath();
        }
    }
}
