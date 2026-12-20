package com.launchdarkly.sdk.clientcore;

/**
 * FDv2 streaming as an initializer: it opens the stream, reports the stream's first result, whether a
 * payload or a failure, and then closes the stream so the data system can run its synchronizers. Internal:
 * not part of either SDK's public API.
 *
 * @param <F> the platform's flag type
 */
public class FDv2StreamingInitializer<F> implements Initializer<F> {
    private final FDv2StreamingSynchronizer<F> stream;

    /**
     * @param stream the stream to read one result from; this initializer owns it and closes it
     */
    public FDv2StreamingInitializer(FDv2StreamingSynchronizer<F> stream) {
        this.stream = stream;
    }

    @Override
    public AwaitFuture<SourceResult<F>> run() {
        final AwaitFuture<SourceResult<F>> first = stream.next();
        // The first result ends the initializer; close() also completes it with a shutdown result.
        first.addListener(stream::close);
        return first;
    }

    @Override
    public void close() {
        stream.close();
    }

    @Override
    public String name() {
        return "StreamingInitializer(V2)";
    }
}
