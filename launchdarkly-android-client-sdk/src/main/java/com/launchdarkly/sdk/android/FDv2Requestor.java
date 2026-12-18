package com.launchdarkly.sdk.android;

/**
 * Interface for making FDv2 polling requests: java-client-core's {@code FDv2Requestor}, under the name the
 * Android SDK's FDv2 sources and tests use. Its {@code FDv2PayloadResponse} is core's.
 */
interface FDv2Requestor extends com.launchdarkly.sdk.clientcore.FDv2Requestor {
}
