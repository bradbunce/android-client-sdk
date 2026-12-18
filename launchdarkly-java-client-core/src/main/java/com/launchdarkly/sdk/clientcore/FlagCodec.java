package com.launchdarkly.sdk.clientcore;

import com.launchdarkly.sdk.json.SerializationException;

/**
 * Builds an SDK's flags from FDv2 data, so core's FDv2 code never names a flag model. Internal: not part of
 * either SDK's public API.
 *
 * @param <F> the SDK's flag type
 */
public interface FlagCodec<F> {
    /**
     * A flag from a {@code put-object}'s object, whose JSON has no key: the key is the envelope's.
     *
     * @throws SerializationException if the JSON is not a flag
     */
    F fromPut(String key, String objectJson) throws SerializationException;

    /** A placeholder for a deleted flag, which a later put with a lower version does not bring back. */
    F deleted(String key, int version);
}
