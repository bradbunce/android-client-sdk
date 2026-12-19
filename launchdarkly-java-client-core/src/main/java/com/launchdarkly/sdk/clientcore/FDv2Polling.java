package com.launchdarkly.sdk.clientcore;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.fdv2.ChangeSet;
import com.launchdarkly.sdk.fdv2.ChangeSetType;
import com.launchdarkly.sdk.fdv2.Selector;
import com.launchdarkly.sdk.internal.fdv2.payloads.FDv2Event;
import com.launchdarkly.sdk.internal.fdv2.sources.FDv2ChangeSet;
import com.launchdarkly.sdk.internal.fdv2.sources.FDv2ProtocolHandler;
import com.launchdarkly.sdk.json.SerializationException;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

/**
 * One FDv2 poll: issue the request, run its events through {@link FDv2ProtocolHandler}, translate the change
 * set into the SDK's flags and map the outcome to a {@link SourceResult}. Internal: not part of either SDK's
 * public API.
 * <p>
 * Shared by the polling initializer, which polls once, the polling synchronizer, which polls on a schedule,
 * and the streaming synchronizer, which polls when the stream sends a {@code ping}.
 */
public final class FDv2Polling {
    private FDv2Polling() {}

    /**
     * Executes a single poll and synchronously returns the corresponding {@link SourceResult}.
     * <p>
     * Exposed as a static method so that non-subclasses (e.g. the streaming synchronizer
     * responding to {@code ping} SSE events) can reuse the same response-processing logic without
     * requiring inheritance or a dedicated instance.
     * <p>
     * Blocks until the HTTP response is available. Error mapping:
     * <ul>
     *   <li>Network / IO error → TERMINAL_ERROR for initializer (oneShot=true); INTERRUPTED
     *       for synchronizer (oneShot=false).</li>
     *   <li>Non-recoverable HTTP error (e.g. 401) → TERMINAL_ERROR for both.</li>
     *   <li>Recoverable HTTP error → TERMINAL_ERROR for initializer; INTERRUPTED for
     *       synchronizer.</li>
     *   <li>304 Not Modified → CHANGE_SET with ChangeSetType.None and empty selector.</li>
     *   <li>200 with events → processed through FDv2ProtocolHandler; CHANGESET → CHANGE_SET
     *       result; GOODBYE → goodbye result; ERROR / INTERNAL_ERROR → INTERRUPTED or
     *       TERMINAL_ERROR depending on oneShot.</li>
     * </ul>
     *
     * @param requestor the requestor to issue the poll with
     * @param codec     builds the SDK's flags
     * @param failures  makes the SDK's failure types
     * @param logger    logger
     * @param selector  the current selector; passed as the {@code basis} query param
     * @param oneShot   true if this is an initializer call (errors map to TERMINAL_ERROR rather
     *                  than INTERRUPTED so the orchestrator does not retry this source)
     * @return the FDv2SourceResult representing the outcome
     */
    public static <F> SourceResult<F> doPoll(
            FDv2Requestor requestor,
            FlagCodec<F> codec,
            SourceFailures failures,
            LDLogger logger,
            Selector selector,
            boolean oneShot) {
        FDv2Requestor.FDv2PayloadResponse response;
        try {
            Future<FDv2Requestor.FDv2PayloadResponse> future = requestor.poll(selector);
            response = future.get();
        } catch (InterruptedException e) {
            return SourceResult.<F>status(SourceResult.Status.interrupted(e), false);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            boolean recoverable = HttpStatusCodes.isTransportFailureRecoverable(cause);
            if (!recoverable) {
                LogHelpers.logExceptionAtErrorLevel(logger, cause, "Polling failed with a certificate error");
            } else if (cause instanceof IOException) {
                LogHelpers.logExceptionAtErrorLevel(logger, cause, "Polling failed with network error");
            } else {
                LogHelpers.logExceptionAtErrorLevel(logger, cause, "Polling failed");
            }
            // An unexpected failure, such as an untrusted certificate, ends a synchronizer, so it is parked.
            return oneShot || !recoverable
                    ? SourceResult.<F>status(SourceResult.Status.terminalError(cause), false)
                    : SourceResult.<F>status(SourceResult.Status.interrupted(cause), false);
        }

        SourceResult<F> result = toResult(response, codec, failures, logger, selector, oneShot)
                .withRetryAfterMillis(response.getRetryAfterMillis());
        return response.isFdv1Fallback() ? result.withFdv1FallbackTtlMillis(response.getFdv1FallbackTtlMillis()) : result;
    }

    private static <F> SourceResult<F> toResult(
            FDv2Requestor.FDv2PayloadResponse response,
            FlagCodec<F> codec,
            SourceFailures failures,
            LDLogger logger,
            Selector selector,
            boolean oneShot) {
        boolean fdv1Fallback = response.isFdv1Fallback();

        // 304 Not Modified: nothing changed
        if (response.getStatusCode() == 304) {
            logger.debug("Polling got 304 Not Modified");
            return SourceResult.<F>changeSet(new ChangeSet<Map<String, F>>(
                    ChangeSetType.None,
                    selector,
                    Collections.<String, F>emptyMap(),
                    response.getEnvironmentId(),
                    true), fdv1Fallback);
        }

        if (!response.isSuccess()) {
            int code = response.getStatusCode();
            boolean recoverable = HttpStatusCodes.isHttpErrorRecoverable(code);
            logger.error("Polling failed with HTTP {}", code);
            Exception failure = failures.invalidResponseCode("Polling request failed", null, code, recoverable);
            if (oneShot || !recoverable) {
                return SourceResult.<F>status(SourceResult.Status.terminalError(failure), fdv1Fallback);
            } else {
                return SourceResult.<F>status(SourceResult.Status.interrupted(failure), fdv1Fallback);
            }
        }

        List<FDv2Event> events = response.getEvents();
        if (events == null || events.isEmpty()) {
            logger.warn("FDv2 polling: response had no events");
            Exception failure = failures.failure("FDv2 polling response contained no events", null, SourceFailures.Kind.INVALID_RESPONSE_BODY);
            return oneShot
                    ? SourceResult.<F>status(SourceResult.Status.terminalError(failure), fdv1Fallback)
                    : SourceResult.<F>status(SourceResult.Status.interrupted(failure), fdv1Fallback);
        }

        FDv2ProtocolHandler handler = new FDv2ProtocolHandler();
        for (FDv2Event event : events) {
            FDv2ProtocolHandler.IFDv2ProtocolAction action;
            try {
                action = handler.handleEvent(event);
            } catch (Exception e) {
                LogHelpers.logExceptionAtErrorLevel(logger, e, "Protocol handler error during polling");
                Exception failure = failures.failure("FDv2 protocol handler error", e, SourceFailures.Kind.INVALID_RESPONSE_BODY);
                return oneShot
                        ? SourceResult.<F>status(SourceResult.Status.terminalError(failure), fdv1Fallback)
                        : SourceResult.<F>status(SourceResult.Status.interrupted(failure), fdv1Fallback);
            }

            switch (action.getAction()) {
                case CHANGESET: {
                    FDv2ChangeSet raw =
                            ((FDv2ProtocolHandler.FDv2ActionChangeset) action).getChangeset();
                    try {
                        ChangeSet<Map<String, F>> changeSet =
                                FDv2ChangeSets.toChangeSet(raw, response.getEnvironmentId(), codec, logger);
                        return SourceResult.<F>changeSet(changeSet, fdv1Fallback);
                    } catch (SerializationException e) {
                        LogHelpers.logExceptionAtErrorLevel(logger, e, "Polling failed to translate changeset");
                        Exception failure = failures.failure("Failed to translate FDv2 polling changeset", e, SourceFailures.Kind.INVALID_RESPONSE_BODY);
                        return oneShot
                                ? SourceResult.<F>status(SourceResult.Status.terminalError(failure), fdv1Fallback)
                                : SourceResult.<F>status(SourceResult.Status.interrupted(failure), fdv1Fallback);
                    }
                }
                case ERROR: {
                    FDv2ProtocolHandler.FDv2ActionError error =
                            (FDv2ProtocolHandler.FDv2ActionError) action;
                    logger.error("Polling received error event: {} - {}",
                            error.getId(), error.getReason());
                    Exception failure = failures.failure("Polling error: " + error.getReason(), null, SourceFailures.Kind.UNKNOWN_ERROR);
                    return oneShot
                            ? SourceResult.<F>status(SourceResult.Status.terminalError(failure), fdv1Fallback)
                            : SourceResult.<F>status(SourceResult.Status.interrupted(failure), fdv1Fallback);
                }
                case GOODBYE: {
                    String reason = ((FDv2ProtocolHandler.FDv2ActionGoodbye) action).getReason();
                    logger.info("Polling received GOODBYE with reason: '{}'", reason);
                    return SourceResult.<F>status(SourceResult.Status.goodbye(reason), fdv1Fallback);
                }
                case INTERNAL_ERROR: {
                    FDv2ProtocolHandler.FDv2ActionInternalError internalError =
                            (FDv2ProtocolHandler.FDv2ActionInternalError) action;
                    logger.error("Polling protocol internal error ({}): {}",
                            internalError.getErrorType(), internalError.getMessage());
                    Exception failure = failures.failure("Polling internal error: " + internalError.getMessage(), null, SourceFailures.Kind.INVALID_RESPONSE_BODY);
                    return oneShot
                            ? SourceResult.<F>status(SourceResult.Status.terminalError(failure), fdv1Fallback)
                            : SourceResult.<F>status(SourceResult.Status.interrupted(failure), fdv1Fallback);
                }
                case NONE:
                    break;
            }
        }

        // Events array processed without yielding a changeset
        logger.warn("FDv2 polling: response events did not produce a changeset");
        Exception failure = failures.failure("FDv2 polling response events produced no changeset", null, SourceFailures.Kind.INVALID_RESPONSE_BODY);
        return oneShot
                ? SourceResult.<F>status(SourceResult.Status.terminalError(failure), fdv1Fallback)
                : SourceResult.<F>status(SourceResult.Status.interrupted(failure), fdv1Fallback);
    }
}
