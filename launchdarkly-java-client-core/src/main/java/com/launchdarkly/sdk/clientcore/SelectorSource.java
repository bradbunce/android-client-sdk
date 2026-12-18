package com.launchdarkly.sdk.clientcore;

import com.launchdarkly.sdk.fdv2.Selector;

/**
 * Provides the current {@link Selector} for an FDv2 data store, which streaming and polling send as the
 * {@code basis} query parameter so the service can answer with an incremental change set. Internal: not part
 * of either SDK's public API.
 * <p>
 * Held in memory only: after startup or a context switch it is {@link Selector#EMPTY}.
 */
public interface SelectorSource {
    /** @return the current selector; never null, and may be {@link Selector#EMPTY} */
    Selector getSelector();
}
