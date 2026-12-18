package com.launchdarkly.sdk.clientcore;

import java.io.Closeable;
import java.util.concurrent.Future;

/**
 * An FDv2 source that produces results for as long as it runs, such as a stream. Internal: not part of either
 * SDK's public API, each of which has its own synchronizer type.
 *
 * @param <F> the SDK's flag type
 */
public interface Synchronizer<F> extends Closeable {
    /** The future completes with the source's next result. */
    Future<SourceResult<F>> next();

    /** A name for logs. */
    default String name() {
        String simple = getClass().getSimpleName();
        return simple.isEmpty() ? getClass().getName() : simple;
    }
}
