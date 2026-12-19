package com.launchdarkly.sdk.clientcore;


import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.fdv2.Selector;
import com.launchdarkly.sdk.internal.fdv2.payloads.FDv2Event;
import com.launchdarkly.sdk.internal.http.HttpHelpers;
import com.launchdarkly.sdk.internal.http.HttpProperties;
import com.launchdarkly.sdk.json.JsonSerialization;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.Charset;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.ConnectionPool;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;


/**
 * Default OkHttp-based implementation of {@link FDv2Requestor}.
 * <p>
 * Builds GET or POST requests to the FDv2 polling endpoint. If the current selector is
 * non-empty, its state is sent as the {@code basis} query parameter. ETag tracking is used
 * to detect 304 Not Modified responses; when the server returns 304 the application layer
 * treats it as {@code ChangeSetType.None} (no flags changed), so no OkHttp disk cache is
 * needed or used. ETag tracking runs only for GET requests.
 * <p>
 * The OkHttpClient is closed by {@link #close()}. Internal: not part of either SDK's public API.
 */
public class DefaultFDv2Requestor implements FDv2Requestor {
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private static final String BASIS_PARAM = "basis";
    private static final String FILTER_PARAM = "filter";
    private static final String WITH_REASONS_PARAM = "withReasons";
    private static final String SECURE_MODE_HASH_PARAM = "h";
    private static final String IF_NONE_MATCH_HEADER = "If-None-Match";
    private static final String ETAG_HEADER = "ETag";

    private final OkHttpClient httpClient;
    private final URI pollingUri;
    /** Headers are built for each request, so an application's header transform sees every one. */
    private final HttpProperties httpProperties;
    private final String secureModeHash;
    private final boolean usePost;
    private final boolean evaluationReasons;
    private final RequestBody postBody;
    private final String payloadFilter;
    private final LDLogger logger;

    private final Object etagLock = new Object();
    /** Last ETag received from the server; guarded by {@link #etagLock}. */
    private String cachedEtag;
    /** The request URI that {@link #cachedEtag} corresponds to; guarded by {@link #etagLock}. */
    private URI lastRequestUri;

    /**
     * @param evaluationContext  the context to evaluate flags for
     * @param baseUri            polling base URI from service endpoints
     * @param getRequestPath     path for GET requests (context appended as a path segment)
     * @param postRequestPath    path for POST requests (context sent in the request body)
     * @param httpProperties     SDK HTTP configuration (timeouts, proxy, TLS, user-agent, etc.)
     * @param usePost            if true, send context in the request body via POST; otherwise
     *                           append the base64-encoded context to the GET path
     * @param evaluationReasons  if true, append {@code withReasons=true} to the query string
     * @param payloadFilter      optional payload filter key; sent as {@code filter} query param
     * @param logger             logger
     */
    public DefaultFDv2Requestor(
            LDContext evaluationContext,
            URI baseUri,
            String getRequestPath,
            String postRequestPath,
            HttpProperties httpProperties,
            boolean usePost,
            boolean evaluationReasons,
            String payloadFilter,
            LDLogger logger) {
        this(evaluationContext, baseUri, getRequestPath, postRequestPath, httpProperties, usePost,
                evaluationReasons, payloadFilter, null, logger);
    }

    /**
     * @param evaluationContext  the context to evaluate flags for
     * @param baseUri            polling base URI from service endpoints
     * @param getRequestPath     path for GET requests (context appended as a path segment)
     * @param postRequestPath    path for POST requests (context sent in the request body)
     * @param httpProperties     SDK HTTP configuration (timeouts, proxy, TLS, user-agent, etc.)
     * @param usePost            if true, send context in the request body via POST; otherwise
     *                           append the base64-encoded context to the GET path
     * @param evaluationReasons  if true, append {@code withReasons=true} to the query string
     * @param payloadFilter      optional payload filter key; sent as {@code filter} query param
     * @param secureModeHash     the context's secure mode hash, sent as the {@code h} query param
     *                           (CSFDV2 3.2.3); null when secure mode is not in use
     * @param logger             logger
     */
    public DefaultFDv2Requestor(
            LDContext evaluationContext,
            URI baseUri,
            String getRequestPath,
            String postRequestPath,
            HttpProperties httpProperties,
            boolean usePost,
            boolean evaluationReasons,
            String payloadFilter,
            String secureModeHash,
            LDLogger logger) {
        this.usePost = usePost;
        this.evaluationReasons = evaluationReasons;
        this.payloadFilter = payloadFilter;
        this.logger = logger;
        this.httpProperties = httpProperties;
        this.secureModeHash = secureModeHash;

        // Precompute the base polling URI for the chosen request method. For GET, the
        // base64-encoded context is a fixed path segment (context never changes after
        // construction). For POST, the context goes in the request body so no path
        // segment is needed.
        URI basePollingUri = HttpHelpers.concatenateUriPath(baseUri,
                usePost ? postRequestPath : getRequestPath);
        this.pollingUri = usePost
                ? basePollingUri
                : HttpHelpers.concatenateUriPath(basePollingUri, Base64Url.encode(
                        JsonSerialization.serialize(evaluationContext).getBytes(Charset.forName("UTF-8"))));
        this.postBody = usePost
                ? RequestBody.create(JsonSerialization.serialize(evaluationContext), JSON)
                : null;

        this.httpClient = httpProperties.toHttpClientBuilder()
                // New connection per request: keeping an idle connection alive causes
                // unwanted background network wakeups on Android when the connection expires.
                .connectionPool(new ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
                .retryOnConnectionFailure(true)
                .build();
    }

    @Override
    public Future<FDv2PayloadResponse> poll(Selector selector) {
        AwaitFuture<FDv2PayloadResponse> future = new AwaitFuture<>();

        try {
            URI requestUri = pollingUri;

            if (!selector.isEmpty()) {
                requestUri = HttpHelpers.addQueryParam(requestUri, BASIS_PARAM, selector.getState());
            }

            if (payloadFilter != null && !payloadFilter.isEmpty()) {
                requestUri = HttpHelpers.addQueryParam(requestUri, FILTER_PARAM, payloadFilter);
            }

            if (evaluationReasons) {
                requestUri = HttpHelpers.addQueryParam(requestUri, WITH_REASONS_PARAM, "true");
            }
            if (secureModeHash != null) {
                requestUri = HttpHelpers.addQueryParam(requestUri, SECURE_MODE_HASH_PARAM, secureModeHash);
            }

            logger.debug("Polling request to: {}", requestUri);

            Request.Builder reqBuilder = new Request.Builder()
                    .url(requestUri.toURL())
                    .headers(httpProperties.toHeadersBuilder().build());

            if (usePost) {
                reqBuilder.post(postBody);
            } else {
                synchronized (etagLock) {
                    if (!requestUri.equals(lastRequestUri)) {
                        cachedEtag = null;
                        lastRequestUri = requestUri;
                    }
                    if (cachedEtag != null) {
                        reqBuilder.header(IF_NONE_MATCH_HEADER, cachedEtag);
                    }
                }
                reqBuilder.get();
            }

            httpClient.newCall(reqBuilder.build()).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                    future.setException(e);
                }

                @Override
                public void onResponse(Call call, Response response) {
                    try {
                        handleResponse(response, future);
                    } finally {
                        response.close();
                    }
                }
            });

        } catch (Exception e) {
            future.setException(e);
        }

        return future;
    }

    private static boolean isFdv1Fallback(Response response) {
        String value = response.header(HeaderConstants.FDV1_FALLBACK_HEADER);
        return value != null && value.equalsIgnoreCase("true");
    }

    private void handleResponse(
            Response response,
            AwaitFuture<FDv2PayloadResponse> future) {
        try {
            int code = response.code();
            boolean fdv1Fallback = isFdv1Fallback(response);
            String environmentId = response.header(HeaderConstants.ENVIRONMENT_ID_HEADER);
            Long fallbackTtl = fdv1Fallback
                    ? HeaderConstants.parseFDv1FallbackTtlMillis(response.header(HeaderConstants.FDV1_FALLBACK_TTL_HEADER))
                    : null;

            if (code == 304) {
                logger.debug("FDv2 polling: 304 Not Modified");
                future.set(FDv2PayloadResponse.notModified(fdv1Fallback).withHeaders(environmentId, fallbackTtl));
                return;
            }

            if (!response.isSuccessful()) {
                // if we get a 400, odds are that a minifier interfered with serialization related types at compile time.  R8 and
                // ProGuard are both common minifiers that end users customize.
                if (code == 400) {
                    logger.error("Received 400 response when fetching flag values. Please check recommended R8 and/or ProGuard settings");
                } else {
                    logger.warn("Polling request failed with HTTP {}", code);
                }
                future.set(FDv2PayloadResponse.failure(code, fdv1Fallback).withHeaders(environmentId, fallbackTtl)
                        .withRetryAfterMillis(RetryAfter.parseMillis(response.header(RetryAfter.HEADER),
                                System.currentTimeMillis())));
                return;
            }

            if (!usePost) {
                synchronized (etagLock) {
                    cachedEtag = response.header(ETAG_HEADER);
                }
            }

            ResponseBody body = response.body();
            if (body == null) {
                future.setException(new IOException("FDv2 polling response had no body"));
                return;
            }

            String bodyStr = body.string();
            logger.debug("Polling response received");
            List<FDv2Event> events = FDv2Event.parseEventsArray(bodyStr);
            future.set(FDv2PayloadResponse.success(events, code, fdv1Fallback).withHeaders(environmentId, fallbackTtl));

        } catch (Exception e) {
            future.setException(e);
        }
    }

    @Override
    public void close() {
        HttpProperties.shutdownHttpClient(httpClient);
    }
}
