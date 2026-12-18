package com.launchdarkly.sdk.clientcore;

import java.io.Closeable;
import java.util.concurrent.Future;

/**
 * An FDv2 source that produces one result, such as a single poll. Internal: not part of either SDK's public
 * API, each of which has its own initializer type.
 *
 * @param <F> the SDK's flag type
 */
public interface Initializer<F> extends Closeable {
    /** Starts the source; the future completes with its one result. */
    Future<SourceResult<F>> run();

    /** A name for logs. */
    default String name() {
        String simple = getClass().getSimpleName();
        return simple.isEmpty() ? getClass().getName() : simple;
    }
}
