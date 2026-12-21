package com.launchdarkly.sdk.clientcore;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import com.launchdarkly.sdk.android.LogCaptureRule;
import com.launchdarkly.sdk.internal.http.HeadersTransformer;

import org.junit.Rule;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

public class RequestHeadersTest {
    @Rule
    public LogCaptureRule logging = new LogCaptureRule();

    @Test
    public void sdkHeadersPutCustomHeadersFirstAndDropAnyThatWouldReplaceTheSdksOwn() {
        Map<String, String> custom = new LinkedHashMap<>();
        custom.put("X-Custom", "c");
        custom.put("user-agent", "fake");
        custom.put("AUTHORIZATION", "stolen");
        Map<String, String> h = RequestHeaders.sdkHeaders(custom, "api_key k", "SDK/1", "W", "2", "application-id/a");

        assertEquals(Arrays.asList("X-Custom", "Authorization", "User-Agent", "X-LaunchDarkly-Wrapper",
                "X-LaunchDarkly-Tags"), new ArrayList<>(h.keySet()));
        assertEquals("api_key k", h.get("Authorization"));
        assertEquals("SDK/1", h.get("User-Agent"));
        assertEquals("W/2", h.get("X-LaunchDarkly-Wrapper"));
        assertEquals("application-id/a", h.get("X-LaunchDarkly-Tags"));
    }

    @Test
    public void sdkHeadersLeaveOutAMissingWrapperAndEmptyTags() {
        Map<String, String> h = RequestHeaders.sdkHeaders(null, "k", "SDK/1", null, "2", "");
        assertEquals(Arrays.asList("Authorization", "User-Agent"), new ArrayList<>(h.keySet()));
        assertEquals("W", RequestHeaders.sdkHeaders(null, "k", "SDK/1", "W", null, null).get("X-LaunchDarkly-Wrapper"));
    }

    @Test
    public void theTransformCanChangeAnyHeaderButUserAgent() {
        Map<String, String> sdk = RequestHeaders.sdkHeaders(null, "k", "SDK/1", "W", null, "application-id/a");
        HeadersTransformer t = RequestHeaders.keepingUserAgent(headers -> {
            headers.put("Authorization", headers.get("Authorization") + ", more");
            headers.remove("X-LaunchDarkly-Tags");
            headers.remove("User-Agent");
            headers.put("user-agent", "fake");
            headers.put("New", "value");
        }, sdk);
        Map<String, String> headers = new LinkedHashMap<>(sdk);
        t.updateHeaders(headers);

        assertEquals("k, more", headers.get("Authorization"));
        assertNull(headers.get("X-LaunchDarkly-Tags"));
        assertNull(headers.get("user-agent"));
        assertEquals("SDK/1", headers.get("User-Agent"));
        assertEquals("value", headers.get("New"));
    }

    @Test
    public void noTransformMeansNoWrapperAndNoUserAgentMeansTheTransformAsIs() {
        assertNull(RequestHeaders.keepingUserAgent(null, new LinkedHashMap<String, String>()));
        HeadersTransformer t = headers -> headers.clear();
        assertSame(t, RequestHeaders.keepingUserAgent(t, new LinkedHashMap<String, String>()));
    }

    @Test
    public void applicationTagsAreInAFixedOrderAndSkipMissingValues() {
        assertEquals("application-id/a application-name/n application-version/1.0 application-version-name/v1",
                RequestHeaders.applicationTags("a", "n", "1.0", "v1", logging.logger));
        assertEquals("application-version/1.0", RequestHeaders.applicationTags(null, "", "1.0", null, logging.logger));
        assertEquals("", RequestHeaders.applicationTags(null, null, null, null, logging.logger));
        logging.assertNoWarningsLogged();
    }

    @Test
    public void anInvalidTagValueIsLeftOutWithAWarning() {
        StringBuilder tooLong = new StringBuilder();
        for (int i = 0; i < 65; i++) {
            tooLong.append('x');
        }
        assertEquals("application-id/ok",
                RequestHeaders.applicationTags("ok", "bad name", tooLong.toString(), null, logging.logger));
        logging.assertWarnLogged("Ignoring invalid application-name value \"bad name\". Contains invalid characters.");
        logging.assertWarnLogged("Ignoring invalid application-version value \"" + tooLong
                + "\". Longer than 64 characters.");
    }

    @Test
    public void invalidTagReasons() {
        assertNull(RequestHeaders.invalidTagReason("a-B_1.2"));
        assertEquals("Empty string.", RequestHeaders.invalidTagReason(""));
        assertEquals("Contains invalid characters.", RequestHeaders.invalidTagReason("a/b"));
    }
}
