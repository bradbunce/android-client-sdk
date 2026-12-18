package com.launchdarkly.sdk.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.launchdarkly.sdk.clientcore.SourceFailures;

import org.junit.Test;

public class AndroidSourceFailuresTest {
    private final SourceFailures failures = AndroidSourceFailures.INSTANCE;

    @Test
    public void eachKindIsItsFailureType() {
        assertEquals(LDFailure.FailureType.NETWORK_FAILURE, ((LDFailure) failures.failure("m", null,
                SourceFailures.Kind.NETWORK_FAILURE)).getFailureType());
        assertEquals(LDFailure.FailureType.INVALID_RESPONSE_BODY, ((LDFailure) failures.failure("m", null,
                SourceFailures.Kind.INVALID_RESPONSE_BODY)).getFailureType());
        assertEquals(LDFailure.FailureType.UNKNOWN_ERROR, ((LDFailure) failures.failure("m", null,
                SourceFailures.Kind.UNKNOWN_ERROR)).getFailureType());
    }

    @Test
    public void theMessageAndCauseAreKept() {
        Exception cause = new Exception("cause");
        Exception withCause = failures.failure("with", cause, SourceFailures.Kind.NETWORK_FAILURE);
        assertEquals("with", withCause.getMessage());
        assertSame(cause, withCause.getCause());
        assertNull(failures.failure("without", null, SourceFailures.Kind.NETWORK_FAILURE).getCause());
    }

    @Test
    public void aResponseCodeFailureCarriesItsCode() {
        Exception failure = failures.invalidResponseCode("m", null, 401, false);
        assertTrue(failure instanceof LDInvalidResponseCodeFailure);
        assertEquals(401, ((LDInvalidResponseCodeFailure) failure).getResponseCode());
        assertFalse(((LDInvalidResponseCodeFailure) failure).isRetryable());
        assertEquals(401, failures.responseCodeOf(failure));
        assertEquals(-1, failures.responseCodeOf(new LDFailure("m", LDFailure.FailureType.NETWORK_FAILURE)));
        assertEquals(-1, failures.responseCodeOf(null));
    }
}
