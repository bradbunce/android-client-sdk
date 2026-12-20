package com.launchdarkly.sdk.clientcore;

import com.launchdarkly.sdk.json.SerializationException;

import java.util.Map;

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

    /**
     * A flag from a {@code put-object}, with the envelope's version as well as its key. An SDK whose flag
     * objects carry no version of their own takes it from here; by default the version is ignored.
     *
     * @param key        the envelope's key
     * @param version    the envelope's version
     * @param objectJson the object's JSON
     * @throws SerializationException if the JSON is not a flag
     */
    default F fromPut(String key, int version, String objectJson) throws SerializationException {
        return fromPut(key, objectJson);
    }

    /** A placeholder for a deleted flag, which a later put with a lower version does not bring back. */
    F deleted(String key, int version);

    /**
     * The flags in an FDv1 polling response: a JSON object of flags keyed by flag key.
     *
     * @throws SerializationException if the JSON is not such an object
     */
    Map<String, F> fromFDv1Flags(String json) throws SerializationException;
}
