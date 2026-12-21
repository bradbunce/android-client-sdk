package com.launchdarkly.sdk.clientcore;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.internal.http.HeadersTransformer;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The headers every request to LaunchDarkly carries, for both SDKs: {@code Authorization}, {@code User-Agent},
 * {@code X-LaunchDarkly-Wrapper} and {@code X-LaunchDarkly-Tags}, plus the rule for the application's header
 * transform. Each SDK supplies the values: its credential format, user agent and application info. Internal: not
 * part of either SDK's public API.
 */
public final class RequestHeaders {
    private RequestHeaders() {}

    /** The credential header. */
    public static final String AUTHORIZATION = "Authorization";
    /** The SDK's name and version (USERAGENT 1.4.1.1). */
    public static final String USER_AGENT = "User-Agent";
    /** The wrapper's name and version (USERAGENT 1.5). */
    public static final String WRAPPER = "X-LaunchDarkly-Wrapper";
    /** The application's tags. */
    public static final String TAGS = "X-LaunchDarkly-Tags";

    private static final String[] SDK_HEADERS = { AUTHORIZATION, USER_AGENT, WRAPPER, TAGS };
    private static final Pattern VALID_TAG_VALUE = Pattern.compile("^[-a-zA-Z0-9._]+$");
    private static final int MAX_TAG_VALUE_LENGTH = 64;

    /**
     * Builds the headers sent with every request. The application's custom headers come first, without any that
     * would replace the SDK's own, which can't be configured that way.
     *
     * @param customHeaders the application's own headers, or null
     * @param authorization the {@code Authorization} value, in the SDK's credential format
     * @param userAgent the {@code User-Agent} value
     * @param wrapperName the wrapper's name, or null for none
     * @param wrapperVersion the wrapper's version, or null
     * @param tags the {@code X-LaunchDarkly-Tags} value from {@link #applicationTags}; empty or null for none
     * @return the headers, in that order
     */
    public static Map<String, String> sdkHeaders(Map<String, String> customHeaders, String authorization,
            String userAgent, String wrapperName, String wrapperVersion, String tags) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (customHeaders != null) {
            for (Map.Entry<String, String> h : customHeaders.entrySet()) {
                if (!isSdkHeader(h.getKey())) {
                    headers.put(h.getKey(), h.getValue());
                }
            }
        }
        headers.put(AUTHORIZATION, authorization);
        headers.put(USER_AGENT, userAgent);
        if (wrapperName != null) {
            headers.put(WRAPPER, wrapperVersion == null ? wrapperName : wrapperName + "/" + wrapperVersion);
        }
        if (tags != null && !tags.isEmpty()) {
            headers.put(TAGS, tags);
        }
        return headers;
    }

    /**
     * Wraps the application's header transform. The transform can change or remove any header except
     * {@code User-Agent}, which the SDK must send (USERAGENT 1.4.1.1): afterwards any {@code User-Agent} it
     * set, in any case, is replaced with the SDK's.
     *
     * @param transform the application's transform, or null
     * @param sdkHeaders the headers from {@link #sdkHeaders}, for the SDK's {@code User-Agent}
     * @return the wrapped transform; null if there is no transform
     */
    public static HeadersTransformer keepingUserAgent(final HeadersTransformer transform,
            Map<String, String> sdkHeaders) {
        if (transform == null) {
            return null;
        }
        final String userAgent = headerValue(sdkHeaders, USER_AGENT);
        if (userAgent == null) {
            return transform;
        }
        return new HeadersTransformer() {
            @Override
            public void updateHeaders(Map<String, String> headers) {
                transform.updateHeaders(headers);
                removeHeader(headers, USER_AGENT);
                headers.put(USER_AGENT, userAgent);
            }
        };
    }

    /**
     * Formats application metadata as space-separated {@code name/value} pairs, in the order {@code application-id},
     * {@code application-name}, {@code application-version} and {@code application-version-name}. A null or empty
     * value is left out; an invalid one is left out with a warning.
     *
     * @param id the application id, or null
     * @param name the application name, or null
     * @param version the application version, or null
     * @param versionName the application version name, or null
     * @param logger for warnings
     * @return the tags; empty if there are none
     */
    public static String applicationTags(String id, String name, String version, String versionName,
            LDLogger logger) {
        StringBuilder sb = new StringBuilder();
        appendTag(sb, "application-id", id, logger);
        appendTag(sb, "application-name", name, logger);
        appendTag(sb, "application-version", version, logger);
        appendTag(sb, "application-version-name", versionName, logger);
        return sb.toString();
    }

    /**
     * Checks a tag value: 1-64 letters, digits, {@code .}, {@code _} or {@code -}.
     *
     * @param value the value
     * @return why the value is invalid, or null if it is valid
     */
    public static String invalidTagReason(String value) {
        if (value.isEmpty()) {
            return "Empty string.";
        }
        if (value.length() > MAX_TAG_VALUE_LENGTH) {
            return "Longer than 64 characters.";
        }
        if (!VALID_TAG_VALUE.matcher(value).matches()) {
            return "Contains invalid characters.";
        }
        return null;
    }

    private static void appendTag(StringBuilder sb, String tagName, String value, LDLogger logger) {
        if (value == null || value.isEmpty()) {
            return;
        }
        String reason = invalidTagReason(value);
        if (reason != null) {
            logger.warn("Ignoring invalid {} value \"{}\". {}", tagName, value, reason);
            return;
        }
        if (sb.length() > 0) {
            sb.append(' ');
        }
        sb.append(tagName).append('/').append(value);
    }

    private static boolean isSdkHeader(String name) {
        for (String h : SDK_HEADERS) {
            if (h.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    private static String headerValue(Map<String, String> headers, String name) {
        for (Map.Entry<String, String> h : headers.entrySet()) {
            if (name.equalsIgnoreCase(h.getKey())) {
                return h.getValue();
            }
        }
        return null;
    }

    private static void removeHeader(Map<String, String> headers, String name) {
        Iterator<String> it = headers.keySet().iterator();
        while (it.hasNext()) {
            if (name.equalsIgnoreCase(it.next())) {
                it.remove();
            }
        }
    }
}
