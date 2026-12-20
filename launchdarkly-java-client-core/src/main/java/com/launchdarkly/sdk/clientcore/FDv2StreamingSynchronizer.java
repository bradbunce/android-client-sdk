package com.launchdarkly.sdk.clientcore;


import com.launchdarkly.eventsource.ConnectStrategy;
import com.launchdarkly.eventsource.ErrorStrategy;
import com.launchdarkly.eventsource.EventSource;
import com.launchdarkly.eventsource.FaultEvent;
import com.launchdarkly.eventsource.HttpConnectStrategy;
import com.launchdarkly.eventsource.MessageEvent;
import com.launchdarkly.eventsource.RetryDelayStrategy;
import com.launchdarkly.eventsource.StreamClosedByCallerException;
import com.launchdarkly.eventsource.StreamEvent;
import com.launchdarkly.eventsource.ResponseHeaders;
import com.launchdarkly.eventsource.StreamException;
import com.launchdarkly.eventsource.StreamHttpErrorException;
import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.fdv2.ChangeSet;
import com.launchdarkly.sdk.fdv2.ChangeSetType;
import com.launchdarkly.sdk.fdv2.Selector;
import com.launchdarkly.sdk.fdv2.SourceResultType;
import com.launchdarkly.sdk.fdv2.SourceSignal;
import com.launchdarkly.sdk.internal.GsonHelpers;
import com.launchdarkly.sdk.internal.events.DiagnosticStore;
import com.launchdarkly.sdk.internal.fdv2.payloads.FDv2Event;
import com.launchdarkly.sdk.internal.fdv2.sources.FDv2ChangeSet;
import com.launchdarkly.sdk.internal.fdv2.sources.FDv2ProtocolHandler;
import com.launchdarkly.sdk.internal.http.HttpHelpers;
import com.launchdarkly.sdk.internal.http.HttpProperties;
import com.launchdarkly.sdk.json.JsonSerialization;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.Charset;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.MediaType;
import okhttp3.RequestBody;


/**
 * FDv2 streaming synchronizer. Internal: not part of either SDK's public API.
 * <p>
 * Maintains a long-lived SSE connection using the {@link EventSource} API.
 * <p>
 * If an optional {@link FDv2Requestor} is supplied, {@code ping} SSE events are handled by
 * issuing a poll request. If no requestor is supplied, {@code ping} events are ignored.
 *
 * @param <F> the SDK's flag type
 */
public class FDv2StreamingSynchronizer<F> implements Synchronizer<F> {
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private static final String METHOD_POST = "POST";
    private static final String PING = "ping";
    private static final long READ_TIMEOUT_MS = 300_000; // 5 minutes
    /** The longest reconnect backoff: RETRY's normal ceiling of 30 seconds. */
    public static final long MAX_RECONNECT_DELAY_MILLIS = 30_000;

    /**
     * The time a stream must stay healthy, from its first valid result, to meet the reset threshold.
     */
    public static final long RESET_THRESHOLD_MILLIS = TimeUnit.SECONDS.toMillis(60);

    private final HttpProperties httpProperties;
    private final URI streamBaseUri;
    private final String streamRequestPath;
    private final boolean usePost;
    private final String secureModeHash;
    private final LDContext evaluationContext;
    private final SelectorSource selectorSource;
    private final FDv2Requestor requestor;
    private final boolean evaluationReasons;
    private final int initialReconnectDelayMillis;
    private final long resetThresholdMillis;
    private final DiagnosticStore diagnosticStore;
    private final FlagCodec<F> codec;
    private final SourceFailures failures;
    private final LDLogger logger;
    private final Executor executor;
    private final ScheduledExecutorService scheduler;

    private final AsyncQueue<SourceResult<F>> resultQueue = new AsyncQueue<>();
    private final AwaitFuture<SourceResult<F>> shutdownFuture = new AwaitFuture<>();
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final FDv2ProtocolHandler protocolHandler = new FDv2ProtocolHandler();
    private final RetryDelayStrategy normalDelay;
    private final ServerDirectedDelay serverDirectedDelay = new ServerDirectedDelay();

    // closeLock guards: closed and the eventSource assignment in startStream.
    private final Object closeLock = new Object();
    private boolean closed = false;
    private volatile EventSource eventSource;
    private volatile long streamStarted = 0;

    private final Object resetThresholdLock = new Object();

    /**
     * The timer that reports that the current stream met its reset threshold, or null if the current stream has
     * not produced a valid result. Guarded by {@link #resetThresholdLock}.
     */
    private ScheduledFuture<?> resetThresholdFuture;

    /**
     * @param evaluationContext            the context to evaluate flags for
     * @param selectorSource               source of the current selector, sent as the request basis
     * @param streamBaseUri                base URI for the stream endpoint
     * @param streamRequestPath            path appended to the base URI for the stream request
     * @param requestor                    optional requestor for handling ping events via poll; may be null
     * @param initialReconnectDelayMillis  delay before reconnecting after an error, in milliseconds
     * @param resetThresholdMillis         time a stream must stay healthy to meet the reset threshold, in
     *                                     milliseconds
     * @param evaluationReasons           true to request evaluation reasons in the stream
     * @param usePost                      true to send the context in the request body via HTTP POST
     * @param httpProperties               HTTP configuration for the stream request
     * @param executor                     executor used to run the streaming loop on a background
     *                                     thread; should use background-priority threads
     * @param scheduler                    scheduler for the reset threshold timer
     * @param codec                        builds the SDK's flags
     * @param failures                     makes the SDK's failure types
     * @param logger                       logger
     * @param diagnosticStore              optional store for stream diagnostics; may be null
     */
    public FDv2StreamingSynchronizer(
            LDContext evaluationContext,
            SelectorSource selectorSource,
            URI streamBaseUri,
            String streamRequestPath,
            FDv2Requestor requestor,
            int initialReconnectDelayMillis,
            long resetThresholdMillis,
            boolean evaluationReasons,
            boolean usePost,
            HttpProperties httpProperties,
            Executor executor,
            ScheduledExecutorService scheduler,
            FlagCodec<F> codec,
            SourceFailures failures,
            LDLogger logger,
            DiagnosticStore diagnosticStore
    ) {
        this(evaluationContext, selectorSource, streamBaseUri, streamRequestPath, requestor,
                initialReconnectDelayMillis, resetThresholdMillis, evaluationReasons, usePost, null, httpProperties,
                executor, scheduler, codec, failures, logger, diagnosticStore);
    }

    /**
     * @param evaluationContext            the context to evaluate flags for
     * @param selectorSource               source of the current selector, sent as the request basis
     * @param streamBaseUri                base URI for the stream endpoint
     * @param streamRequestPath            path appended to the base URI for the stream request
     * @param requestor                    optional requestor for handling ping events via poll; may be null
     * @param initialReconnectDelayMillis  delay before reconnecting after an error, in milliseconds
     * @param resetThresholdMillis         time a stream must stay healthy to meet the reset threshold, in
     *                                     milliseconds
     * @param evaluationReasons           true to request evaluation reasons in the stream
     * @param usePost                      true to send the context in the request body via HTTP POST
     * @param secureModeHash               the context's secure mode hash, sent as the {@code h} query
     *                                     parameter (CSFDV2 3.2.3); null when secure mode is not in use
     * @param httpProperties               HTTP configuration for the stream request
     * @param executor                     executor used to run the streaming loop on a background
     *                                     thread; should use background-priority threads
     * @param scheduler                    scheduler for the reset threshold timer
     * @param codec                        builds the SDK's flags
     * @param failures                     makes the SDK's failure types
     * @param logger                       logger
     * @param diagnosticStore              optional store for stream diagnostics; may be null
     */
    public FDv2StreamingSynchronizer(
            LDContext evaluationContext,
            SelectorSource selectorSource,
            URI streamBaseUri,
            String streamRequestPath,
            FDv2Requestor requestor,
            int initialReconnectDelayMillis,
            long resetThresholdMillis,
            boolean evaluationReasons,
            boolean usePost,
            String secureModeHash,
            HttpProperties httpProperties,
            Executor executor,
            ScheduledExecutorService scheduler,
            FlagCodec<F> codec,
            SourceFailures failures,
            LDLogger logger,
            DiagnosticStore diagnosticStore
    ) {
        this.evaluationContext = evaluationContext;
        this.selectorSource = selectorSource;
        this.streamBaseUri = streamBaseUri;
        this.streamRequestPath = streamRequestPath;
        this.requestor = requestor;
        this.initialReconnectDelayMillis = initialReconnectDelayMillis;
        this.resetThresholdMillis = resetThresholdMillis;
        this.evaluationReasons = evaluationReasons;
        this.usePost = usePost;
        this.secureModeHash = secureModeHash;
        this.httpProperties = httpProperties;
        this.executor = executor;
        this.scheduler = scheduler;
        this.codec = codec;
        this.failures = failures;
        this.logger = logger;
        this.diagnosticStore = diagnosticStore;
        this.normalDelay = RetryDelayStrategy.defaultStrategy()
                .initialDelay(initialReconnectDelayMillis, TimeUnit.MILLISECONDS)
                .maxDelay(MAX_RECONNECT_DELAY_MILLIS, TimeUnit.MILLISECONDS);
    }

    @Override
    public AwaitFuture<SourceResult<F>> next() {
        boolean shouldStart;
        synchronized (closeLock) {
            shouldStart = !closed && !started.getAndSet(true);
        }
        if (shouldStart) {
            startStream();
        }
        return CoreFutures.anyOf(shutdownFuture, resultQueue.take());
    }

    @Override
    public void close() {
        EventSource esToClose;
        synchronized (closeLock) {
            if (closed) {
                return;
            }
            closed = true;
            esToClose = eventSource;
            eventSource = null;
        }
        if (esToClose != null) {
            esToClose.close();
        }
        if (requestor != null) {
            try {
                requestor.close();
            } catch (IOException ignored) {
            }
        }
        cancelResetThresholdTimer();
        shutdownFuture.set(SourceResult.<F>status(SourceResult.Status.shutdown(), false));
    }

    private void startStream() {
        HttpConnectStrategy connectStrategy = ConnectStrategy.http(getStreamUri())
                .clientBuilderActions(clientBuilder -> {
                    httpProperties.applyToHttpClientBuilder(clientBuilder);
                    clientBuilder.readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                    clientBuilder.addInterceptor(StreamContentType.REQUIRE_EVENT_STREAM);
                })
                .requestTransformer(request -> {
                    Selector selector = selectorSource.getSelector();
                    URI currentUri = request.url().uri();
                    URI updatedUri = currentUri;

                    if (!selector.isEmpty()) {
                        updatedUri = HttpHelpers.addQueryParam(updatedUri, "basis", selector.getState());
                    }

                    okhttp3.Request.Builder reqBuilder = request.newBuilder()
                            .headers(request.headers().newBuilder()
                                    .addAll(httpProperties.toHeadersBuilder().build())
                                    .build());

                    if (!updatedUri.equals(currentUri)) {
                        reqBuilder.url(updatedUri.toString());
                    }
                    return reqBuilder.build();
                });

        if (usePost) {
            connectStrategy = connectStrategy.methodAndBody(
                    METHOD_POST,
                    RequestBody.create(JsonSerialization.serialize(evaluationContext), JSON));
        }

        EventSource es = new EventSource.Builder(connectStrategy)
                // Both are registered, so that activateRetryDelay can switch between them; the first is the default.
                .retryDelayStrategy(normalDelay)
                .retryDelayStrategy(serverDirectedDelay)
                .errorStrategy(ErrorStrategy.alwaysContinue())
                .build();

        synchronized (closeLock) {
            if (closed) {
                es.close();
                return;
            }
            eventSource = es;
        }

        executor.execute(() -> {
            streamStarted = System.currentTimeMillis();
            try {
                for (StreamEvent event : es.anyEvents()) {
                    if (closed) {
                        break;
                    }
                    if (event instanceof MessageEvent) {
                        handleMessage((MessageEvent) event);
                    } else if (event instanceof FaultEvent) {
                        handleError((FaultEvent) event);
                    }
                    // CommentEvent (SSE comment/heartbeat line) — no action needed
                }
            } catch (Exception e) {
                synchronized (closeLock) {
                    if (closed) {
                        return;
                    }
                }
                LogHelpers.logExceptionAtErrorLevel(logger, e, "Stream thread ended with unexpected exception");
                cancelResetThresholdTimer();
                recordStreamInit(true);
                // The stream thread has ended and does not restart, so the failure is terminal.
                shutdownFuture.set(SourceResult.<F>status(
                        SourceResult.Status.terminalError(
                                failures.failure("Stream thread ended unexpectedly", e, SourceFailures.Kind.UNKNOWN_ERROR)),
                        false));
            } finally {
                es.close();
            }
        });
    }

    private URI getStreamUri() {
        URI uri = HttpHelpers.concatenateUriPath(streamBaseUri, streamRequestPath);
        if (!usePost) {
            uri = HttpHelpers.concatenateUriPath(uri, Base64Url.encode(
                    JsonSerialization.serialize(evaluationContext).getBytes(Charset.forName("UTF-8"))));
        }
        if (evaluationReasons) {
            uri = HttpHelpers.addQueryParam(uri, "withReasons", "true");
        }
        if (secureModeHash != null) {
            uri = HttpHelpers.addQueryParam(uri, "h", secureModeHash);
        }
        return uri;
    }

    private void recordStreamInit(boolean failed) {
        long start = streamStarted;
        if (diagnosticStore != null && start != 0) {
            diagnosticStore.recordStreamInit(start, System.currentTimeMillis() - start, failed);
        }
    }

    /**
     * Starts the reset threshold timer if the current stream does not have one yet. Call this for each
     * valid result, so that the first valid result on a stream starts the timer.
     */
    private void startResetThresholdTimerIfNeeded() {
        synchronized (resetThresholdLock) {
            if (resetThresholdFuture != null) {
                return;
            }
            resetThresholdFuture = scheduler.schedule(
                    this::reportResetThresholdMet,
                    resetThresholdMillis,
                    TimeUnit.MILLISECONDS);
        }
    }

    /**
     * Stops the reset threshold timer of the current stream. Call this when the stream ends or fails.
     */
    private void cancelResetThresholdTimer() {
        synchronized (resetThresholdLock) {
            if (resetThresholdFuture != null) {
                resetThresholdFuture.cancel(false);
                resetThresholdFuture = null;
            }
        }
    }

    private void reportResetThresholdMet() {
        synchronized (resetThresholdLock) {
            // The timer can start to run before a cancel. Do not report anything for a stream that ended.
            if (resetThresholdFuture == null) {
                return;
            }
            ChangeSet<Map<String, F>> noChanges = new ChangeSet<>(
                    ChangeSetType.None,
                    Selector.EMPTY,
                    Collections.<String, F>emptyMap(),
                    /* environmentId= */ null,
                    /* shouldPersist= */ true);
            resultQueue.put(SourceResult.changeSet(noChanges, /* fdv1Fallback= */ false).withResetThresholdMet());
        }
    }

    private static Long fallbackTtl(ResponseHeaders headers) {
        return headers == null ? null
                : HeaderConstants.parseFDv1FallbackTtlMillis(headers.value(HeaderConstants.FDV1_FALLBACK_TTL_HEADER));
    }

    private static <F> SourceResult<F> withFallbackTtl(SourceResult<F> result, Long ttlMillis) {
        return result.isFdv1Fallback() ? result.withFdv1FallbackTtlMillis(ttlMillis) : result;
    }

    private static boolean isFdv1Fallback(ResponseHeaders headers) {
        if (headers == null) {
            return false;
        }
        String value = headers.value(HeaderConstants.FDV1_FALLBACK_HEADER);
        return value != null && value.equalsIgnoreCase("true");
    }

    void handleMessage(MessageEvent event) {
        String eventName = event.getEventName();
        String eventData = event.getData();
        logger.debug("onMessage: {}: {}", eventName, eventData);

        if (PING.equalsIgnoreCase(eventName)) {
            handlePing();
            return;
        }

        boolean fdv1Fallback = isFdv1Fallback(event.getHeaders());
        Long fallbackTtl = fdv1Fallback ? fallbackTtl(event.getHeaders()) : null;
        String environmentId = event.getHeaders() == null
                ? null : event.getHeaders().value(HeaderConstants.ENVIRONMENT_ID_HEADER);

        FDv2Event fdv2Event;
        try {
            fdv2Event = new FDv2Event(eventName,
                    GsonHelpers.gsonInstance().fromJson(eventData, com.google.gson.JsonElement.class));
        } catch (Exception e) {
            LogHelpers.logExceptionAtErrorLevel(logger, e, "Failed to parse SSE event '{}'", eventName);
            resultQueue.put(withFallbackTtl(SourceResult.<F>status(
                    SourceResult.Status.interrupted(
                            failures.failure("Failed to parse SSE event", e, SourceFailures.Kind.INVALID_RESPONSE_BODY)),
                    fdv1Fallback), fallbackTtl));
            restartStream(true);
            return;
        }

        FDv2ProtocolHandler.IFDv2ProtocolAction action;
        try {
            action = protocolHandler.handleEvent(fdv2Event);
        } catch (Exception e) {
            LogHelpers.logExceptionAtErrorLevel(logger, e, "Protocol handler error for event '{}'", eventName);
            resultQueue.put(withFallbackTtl(SourceResult.<F>status(
                    SourceResult.Status.interrupted(
                            failures.failure("Protocol handler error", e, SourceFailures.Kind.INVALID_RESPONSE_BODY)),
                    fdv1Fallback), fallbackTtl));
            restartStream(true);
            return;
        }

        switch (action.getAction()) {
            case CHANGESET: {
                FDv2ChangeSet raw = ((FDv2ProtocolHandler.FDv2ActionChangeset) action).getChangeset();
                try {
                    ChangeSet<Map<String, F>> changeSet =
                            FDv2ChangeSets.toChangeSet(raw, environmentId, codec, logger);
                    recordStreamInit(false);
                    streamStarted = 0;
                    resultQueue.put(withFallbackTtl(SourceResult.changeSet(changeSet, fdv1Fallback), fallbackTtl));
                    startResetThresholdTimerIfNeeded();
                } catch (Exception e) {
                    LogHelpers.logExceptionAtErrorLevel(logger, e, "Failed to translate changeset");
                    SourceResult<F> result = SourceResult.<F>status(SourceResult.Status.interrupted(
                        failures.failure("Failed to translate changeset", e, SourceFailures.Kind.INVALID_RESPONSE_BODY)),
                        fdv1Fallback);
                    resultQueue.put(withFallbackTtl(result, fallbackTtl));
                    restartStream(true);
                }
                break;
            }
            case ERROR: {
                // Per the FDv2 protocol, server-sent error events are non-fatal: the protocol
                // handler discards the payload and we remain connected.
                FDv2ProtocolHandler.FDv2ActionError error =
                        (FDv2ProtocolHandler.FDv2ActionError) action;
                logger.error("Received error from server: {} - {}",
                        error.getId(), error.getReason());
                break;
            }
            case GOODBYE: {
                String reason = ((FDv2ProtocolHandler.FDv2ActionGoodbye) action).getReason();
                logger.info("Stream received GOODBYE with reason: '{}'", reason);
                resultQueue.put(withFallbackTtl(SourceResult.<F>status(SourceResult.Status.goodbye(reason), fdv1Fallback), fallbackTtl));
                restartStream(false);
                break;
            }
            case INTERNAL_ERROR: {
                FDv2ProtocolHandler.FDv2ActionInternalError internalError =
                        (FDv2ProtocolHandler.FDv2ActionInternalError) action;
                logger.error("FDv2 protocol internal error ({}): {}",
                        internalError.getErrorType(), internalError.getMessage());
                cancelResetThresholdTimer();
                resultQueue.put(withFallbackTtl(SourceResult.<F>status(
                        SourceResult.Status.interrupted(
                                failures.failure("FDv2 protocol internal error: " + internalError.getMessage(), null, SourceFailures.Kind.INVALID_RESPONSE_BODY)),
                        fdv1Fallback), fallbackTtl));
                // Only restart for invalid-data errors (bad payload or JSON); for unknown events
                // or protocol sequence violations the stream may still be healthy.
                FDv2ProtocolHandler.FDv2ProtocolErrorType errorType = internalError.getErrorType();
                if (errorType == FDv2ProtocolHandler.FDv2ProtocolErrorType.MISSING_PAYLOAD ||
                        errorType == FDv2ProtocolHandler.FDv2ProtocolErrorType.JSON_ERROR) {
                    restartStream(true);
                }
                break;
            }
            case NONE:
                break;
        }
    }

    /**
     * Handles a {@code ping} SSE event by issuing a poll request synchronously on the calling
     * (streaming) thread. Blocking the streaming thread prevents any subsequent stream events
     * from being processed until the poll response has been enqueued, which ensures ordering
     * and prevents concurrent in-flight requests. If no requestor was supplied at construction,
     * the event is silently ignored.
     */
    private void handlePing() {
        if (requestor == null) {
            logger.debug("Stream received ping but no requestor configured; ignoring");
            return;
        }
        logger.debug("Stream received ping; fetching payload via poll");
        SourceResult<F> result = FDv2Polling.doPoll(requestor, codec, failures, logger,
                selectorSource.getSelector(), false);
        if (result.getStatus() != null && result.getStatus().getState() == SourceSignal.INTERRUPTED) {
            cancelResetThresholdTimer();
        }
        resultQueue.put(result);
        if (result.getResultType() == SourceResultType.CHANGE_SET) {
            startResetThresholdTimerIfNeeded();
        }
    }

    private void handleError(FaultEvent event) {
        StreamException t = event.getCause();
        if (t instanceof StreamClosedByCallerException) {
            return;
        }

        cancelResetThresholdTimer();
        recordStreamInit(true);
        protocolHandler.reset();

        boolean fdv1Fallback = isFdv1Fallback(event.getHeaders());
        Long fallbackTtl = fdv1Fallback ? fallbackTtl(event.getHeaders()) : null;

        if (t instanceof StreamHttpErrorException) {
            StreamHttpErrorException httpError = (StreamHttpErrorException) t;
            if (!fdv1Fallback && isFdv1Fallback(httpError.getHeaders())) {
                fdv1Fallback = true;
                fallbackTtl = fallbackTtl(httpError.getHeaders());
            }
            int code = httpError.getCode();
            boolean recoverable = HttpStatusCodes.isHttpErrorRecoverable(code);
            Long retryAfter = httpError.getHeaders() == null ? null
                    : RetryAfter.parseMillis(httpError.getHeaders().value(RetryAfter.HEADER), System.currentTimeMillis());
            Exception failure = failures.invalidResponseCode(
                    "Unexpected response code from stream", t, code, recoverable);

            if (!recoverable) {
                logger.error("Encountered non-retriable error: {}. Aborting connection to stream. Verify correct Mobile Key and Stream URI", code);
                endStream(withFallbackTtl(SourceResult.<F>status(
                        SourceResult.Status.terminalError(failure), fdv1Fallback), fallbackTtl)
                        .withRetryAfterMillis(retryAfter));
            } else {
                logger.warn("Stream received HTTP error {}; will retry", code);
                streamStarted = System.currentTimeMillis();
                resultQueue.put(withFallbackTtl(SourceResult.<F>status(SourceResult.Status.interrupted(failure), fdv1Fallback), fallbackTtl)
                        .withRetryAfterMillis(retryAfter));
                // The next reconnect waits for the server's Retry-After, if it sent one, by up to an hour.
                activateRetryDelay(retryAfter);
            }
        } else if (StreamContentType.isUnexpectedContentType(t)) {
            // A successful response that is not an event stream is a normal failure (RETRY 1.6.2): reconnect.
            logger.warn("Stream failed: {}; will retry", StreamContentType.message(t));
            activateRetryDelay(null);
            streamStarted = System.currentTimeMillis();
            resultQueue.put(withFallbackTtl(SourceResult.<F>status(
                    SourceResult.Status.interrupted(
                            failures.failure("Stream response was not an event stream", t,
                                    SourceFailures.Kind.INVALID_RESPONSE_BODY)),
                    fdv1Fallback), fallbackTtl));
        } else if (!HttpStatusCodes.isTransportFailureRecoverable(t)) {
            // An unexpected failure, such as an untrusted certificate, will not pass on a reconnect: stop, to be parked.
            LogHelpers.logExceptionAtErrorLevel(logger, t, "Stream failed with a certificate error; aborting connection to stream");
            endStream(withFallbackTtl(SourceResult.<F>status(
                    SourceResult.Status.terminalError(
                            failures.failure("Stream certificate error", t, SourceFailures.Kind.NETWORK_FAILURE)),
                    fdv1Fallback), fallbackTtl));
        } else {
            LogHelpers.logExceptionAtWarnLevel(logger, t, "Stream network error");
            activateRetryDelay(null);
            streamStarted = System.currentTimeMillis();
            resultQueue.put(withFallbackTtl(SourceResult.<F>status(
                    SourceResult.Status.interrupted(
                            failures.failure("Stream network error", t, SourceFailures.Kind.NETWORK_FAILURE)),
                    fdv1Fallback), fallbackTtl));
        }
    }

    /**
     * Stops the stream for good after a failure that reconnecting will not fix, and reports it through the
     * shutdown future, so every current and later {@link #next()} returns it.
     *
     * @param result the terminal error
     */
    private void endStream(SourceResult<F> result) {
        shutdownFuture.set(result);
        EventSource es;
        synchronized (closeLock) {
            closed = true;
            es = eventSource;
            eventSource = null;
        }
        if (es != null) {
            es.close();
        }
        if (requestor != null) {
            try {
                requestor.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * Makes the next reconnect wait for the server's {@code Retry-After}, or go back to the normal backoff.
     *
     * @param retryAfterMillis the server's wait, or null for the normal backoff
     */
    private void activateRetryDelay(Long retryAfterMillis) {
        EventSource es = eventSource;
        if (es == null) {
            return;
        }
        if (retryAfterMillis != null) {
            serverDirectedDelay.delayMillis = Math.min(retryAfterMillis, RetryAfter.MAX_SERVER_DIRECTED_DELAY_MILLIS);
            es.activateRetryDelayStrategy(serverDirectedDelay);
        } else {
            es.activateRetryDelayStrategy(normalDelay);
        }
    }

    /** A fixed reconnect delay, set from a {@code Retry-After}. */
    private static final class ServerDirectedDelay extends RetryDelayStrategy {
        volatile long delayMillis;

        @Override
        public long getDelayMillis() {
            return delayMillis;
        }

        @Override
        public RetryDelayStrategy getNext() {
            return this;
        }
    }

    /**
     * Interrupts the current connection so the EventSource reconnects immediately on the
     * streaming thread, and resets the diagnostic timer for the new connection attempt.
     * {@link EventSource#interrupt()} is safe to call from the streaming thread itself.
     *
     * @param failed true if the restart is due to an error (for diagnostic recording)
     */
    private void restartStream(boolean failed) {
        cancelResetThresholdTimer();
        recordStreamInit(failed);
        streamStarted = System.currentTimeMillis();

        EventSource es;
        synchronized (closeLock) {
            if (closed) {
                return;
            }
            es = eventSource;
        }

        if (es != null) {
            es.interrupt();
        }
        protocolHandler.reset();
    }

    @Override
    public String name() {
        return "StreamingSynchronizer(V2)";
    }
}
