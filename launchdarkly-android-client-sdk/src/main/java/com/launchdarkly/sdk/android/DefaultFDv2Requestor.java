package com.launchdarkly.sdk.android;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.internal.http.HttpProperties;

import java.net.URI;

/** java-client-core's OkHttp-based FDv2 polling requestor, as the Android SDK's {@link FDv2Requestor}. */
final class DefaultFDv2Requestor extends com.launchdarkly.sdk.clientcore.DefaultFDv2Requestor
        implements FDv2Requestor {
    DefaultFDv2Requestor(
            @NonNull LDContext evaluationContext,
            @NonNull URI baseUri,
            @NonNull String getRequestPath,
            @NonNull String postRequestPath,
            @NonNull HttpProperties httpProperties,
            boolean usePost,
            boolean evaluationReasons,
            @Nullable String payloadFilter,
            @NonNull LDLogger logger) {
        super(evaluationContext, baseUri, getRequestPath, postRequestPath, httpProperties, usePost,
                evaluationReasons, payloadFilter, logger);
    }
}
