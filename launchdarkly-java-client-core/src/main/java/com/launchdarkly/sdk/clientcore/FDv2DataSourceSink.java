package com.launchdarkly.sdk.clientcore;

import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.fdv2.ChangeSet;

import java.util.Map;

/**
 * Where the FDv2 data source sends its data and status, so the SDK can update its flag store and report the
 * status in its own types. Internal: not part of either SDK's public API.
 *
 * @param <F> the SDK's flag type
 */
public interface FDv2DataSourceSink<F> {
    /** The data source's state, as the SDK's own data source state reports it. */
    enum State {
        /** The data source has current data. */
        VALID,
        /** The data source had a failure, or no source is running, and it is trying again. */
        INTERRUPTED,
        /** The data source has stopped and sends no more data. */
        OFF
    }

    /**
     * Applies a change set to the SDK's store. The store also keeps the selector, which the sources read through a
     * {@link SelectorSource}, so the SDK must replace it with the change set's selector, even an empty one: a
     * payload without a selector, such as FDv1 data, discards the selector held (CSFDV2 3.2.1). Because the
     * selector lives in the store, it survives the data source: an SDK switching connection modes with a selector
     * held builds the next data source without initializers (CONNMODE 2.0.1), and its synchronizers send that
     * selector as their basis.
     *
     * @param context   the context the change set is for
     * @param changeSet the change set; a delta or an up-to-date response is applied only when a basis is held
     */
    void apply(LDContext context, ChangeSet<Map<String, F>> changeSet);

    /**
     * @param failure the failure that caused the change, or null
     */
    void setStatus(State state, Throwable failure);
}
