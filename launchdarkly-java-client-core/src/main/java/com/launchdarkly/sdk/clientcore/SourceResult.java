package com.launchdarkly.sdk.clientcore;

import com.launchdarkly.sdk.fdv2.ChangeSet;
import com.launchdarkly.sdk.fdv2.SourceResultType;
import com.launchdarkly.sdk.fdv2.SourceSignal;

import java.util.Map;

/**
 * What an FDv2 {@link Initializer} or {@link Synchronizer} produced: a change set, or a status such as an
 * interruption or a goodbye. Internal: not part of either SDK's public API.
 * <p>
 * Generic over the flag type, so each SDK keeps its own flag model. The change set's map is passed through
 * as it is: converting a result to an SDK's public result type never copies it.
 *
 * @param <F> the SDK's flag type
 */
public final class SourceResult<F> {
    /** A result that is not a change set. */
    public static final class Status {
        private final SourceSignal state;
        private final Throwable error;
        private final String reason;

        private Status(SourceSignal state, Throwable error, String reason) {
            this.state = state;
            this.error = error;
            this.reason = reason;
        }

        /** The service said goodbye; the source may connect again. */
        public static Status goodbye(String reason) {
            return new Status(SourceSignal.GOODBYE, null, reason);
        }

        /** The source failed in a way it may recover from. */
        public static Status interrupted(Throwable error) {
            return new Status(SourceSignal.INTERRUPTED, error, null);
        }

        /** The source failed and will not recover. */
        public static Status terminalError(Throwable error) {
            return new Status(SourceSignal.TERMINAL_ERROR, error, null);
        }

        /** The source was closed. */
        public static Status shutdown() {
            return new Status(SourceSignal.SHUTDOWN, null, null);
        }

        public SourceSignal getState() {
            return state;
        }

        /** @return the failure, or null */
        public Throwable getError() {
            return error;
        }

        /** @return the goodbye's reason, or null */
        public String getReason() {
            return reason;
        }
    }

    private final SourceResultType resultType;
    private final ChangeSet<Map<String, F>> changeSet;
    private final Status status;
    private final boolean fdv1Fallback;
    private final boolean resetThresholdMet;
    private final Long fdv1FallbackTtlMillis;
    private final Long retryAfterMillis;

    private SourceResult(SourceResultType resultType, ChangeSet<Map<String, F>> changeSet, Status status,
                         boolean fdv1Fallback, boolean resetThresholdMet, Long fdv1FallbackTtlMillis,
                         Long retryAfterMillis) {
        this.resultType = resultType;
        this.changeSet = changeSet;
        this.status = status;
        this.fdv1Fallback = fdv1Fallback;
        this.resetThresholdMet = resetThresholdMet;
        this.fdv1FallbackTtlMillis = fdv1FallbackTtlMillis;
        this.retryAfterMillis = retryAfterMillis;
    }

    /**
     * @param fdv1Fallback whether the service asked the SDK to fall back to FDv1
     */
    public static <F> SourceResult<F> changeSet(ChangeSet<Map<String, F>> changeSet, boolean fdv1Fallback) {
        return new SourceResult<>(SourceResultType.CHANGE_SET, changeSet, null, fdv1Fallback, false, null, null);
    }

    /**
     * @param fdv1Fallback whether the service asked the SDK to fall back to FDv1
     */
    public static <F> SourceResult<F> status(Status status, boolean fdv1Fallback) {
        return new SourceResult<>(SourceResultType.STATUS, null, status, fdv1Fallback, false, null, null);
    }

    /**
     * A result from an SDK's public type, keeping each of its fields, the reset-threshold flag included.
     */
    public static <F> SourceResult<F> of(SourceResultType resultType, ChangeSet<Map<String, F>> changeSet,
                                         Status status, boolean fdv1Fallback, boolean resetThresholdMet) {
        return new SourceResult<>(resultType, changeSet, status, fdv1Fallback, resetThresholdMet, null, null);
    }

    public SourceResultType getResultType() {
        return resultType;
    }

    /** @return the change set, or null for a status */
    public ChangeSet<Map<String, F>> getChangeSet() {
        return changeSet;
    }

    /** @return the status, or null for a change set */
    public Status getStatus() {
        return status;
    }

    public boolean isFdv1Fallback() {
        return fdv1Fallback;
    }

    /** Whether the synchronizer has delivered long enough for its retry state to reset. */
    public boolean isResetThresholdMet() {
        return resetThresholdMet;
    }

    /**
     * The fallback TTL the server sent with an FDv1 fallback directive.
     *
     * @return the TTL in milliseconds, or null if the server sent none or an invalid one
     */
    public Long getFdv1FallbackTtlMillis() {
        return fdv1FallbackTtlMillis;
    }

    /**
     * The wait the server asked for with {@code Retry-After} on a failure.
     *
     * @return the wait in milliseconds, or null if it asked for none
     */
    public Long getRetryAfterMillis() {
        return retryAfterMillis;
    }

    /**
     * This result with the server's {@code Retry-After}.
     *
     * @param retryAfterMillis the wait from {@link RetryAfter#parseMillis}, or null
     */
    public SourceResult<F> withRetryAfterMillis(Long retryAfterMillis) {
        if (retryAfterMillis == null && this.retryAfterMillis == null) {
            return this;
        }
        return new SourceResult<>(resultType, changeSet, status, fdv1Fallback, resetThresholdMet,
                fdv1FallbackTtlMillis, retryAfterMillis);
    }

    /**
     * This result, marked as carrying an FDv1 fallback directive or not.
     *
     * @param fdv1Fallback whether the service asked the SDK to fall back to FDv1
     */
    public SourceResult<F> withFdv1Fallback(boolean fdv1Fallback) {
        if (fdv1Fallback == this.fdv1Fallback) {
            return this;
        }
        return new SourceResult<>(resultType, changeSet, status, fdv1Fallback, resetThresholdMet,
                fdv1FallbackTtlMillis, retryAfterMillis);
    }

    /** This result, marked as meeting the reset threshold. */
    public SourceResult<F> withResetThresholdMet() {
        return new SourceResult<>(resultType, changeSet, status, fdv1Fallback, true, fdv1FallbackTtlMillis,
                retryAfterMillis);
    }

    /**
     * This result with the server's fallback TTL.
     *
     * @param ttlMillis the TTL from {@link HeaderConstants#parseFDv1FallbackTtlMillis}, or null
     */
    public SourceResult<F> withFdv1FallbackTtlMillis(Long ttlMillis) {
        if (ttlMillis == null && fdv1FallbackTtlMillis == null) {
            return this;
        }
        return new SourceResult<>(resultType, changeSet, status, fdv1Fallback, resetThresholdMet, ttlMillis,
                retryAfterMillis);
    }
}
