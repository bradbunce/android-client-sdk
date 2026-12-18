package com.launchdarkly.sdk.android;

import com.launchdarkly.sdk.clientcore.SourceFailures;

/** Reports java-client-core's FDv2 failures as Android's public {@link LDFailure} types. */
final class AndroidSourceFailures implements SourceFailures {
    static final AndroidSourceFailures INSTANCE = new AndroidSourceFailures();

    private AndroidSourceFailures() {}

    @Override
    public Exception failure(String message, Throwable cause, Kind kind) {
        LDFailure.FailureType type;
        switch (kind) {
            case NETWORK_FAILURE:
                type = LDFailure.FailureType.NETWORK_FAILURE;
                break;
            case INVALID_RESPONSE_BODY:
                type = LDFailure.FailureType.INVALID_RESPONSE_BODY;
                break;
            default:
                type = LDFailure.FailureType.UNKNOWN_ERROR;
                break;
        }
        return cause == null ? new LDFailure(message, type) : new LDFailure(message, cause, type);
    }

    @Override
    public Exception invalidResponseCode(String message, Throwable cause, int responseCode, boolean retryable) {
        return new LDInvalidResponseCodeFailure(message, cause, responseCode, retryable);
    }

    @Override
    public int responseCodeOf(Throwable failure) {
        return failure instanceof LDInvalidResponseCodeFailure
                ? ((LDInvalidResponseCodeFailure) failure).getResponseCode() : -1;
    }
}
