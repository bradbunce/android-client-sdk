package com.launchdarkly.sdk.clientcore;

/**
 * Builds a new initializer or synchronizer each time the FDv2 data source needs one. Internal: not part of
 * either SDK's public API.
 *
 * @param <T> what it builds
 */
public interface SourceFactory<T> {
    /** @return a new source, or null to skip this one */
    T build();
}
