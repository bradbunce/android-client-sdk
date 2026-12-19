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

    void apply(LDContext context, ChangeSet<Map<String, F>> changeSet);

    /**
     * @param failure the failure that caused the change, or null
     */
    void setStatus(State state, Throwable failure);
}
