package com.launchdarkly.sdk.android;

import com.launchdarkly.sdk.android.DataModel.Flag;

/**
 * An Android source that wraps one of java-client-core's. The FDv2 data source runs the core source itself,
 * so that what Android's public result type has no room for, such as the server's fallback TTL, still
 * reaches it.
 */
final class CoreBacked {
    private CoreBacked() {}

    interface CoreSynchronizer {
        com.launchdarkly.sdk.clientcore.Synchronizer<Flag> core();
    }

    interface CoreInitializer {
        com.launchdarkly.sdk.clientcore.Initializer<Flag> core();
    }
}
