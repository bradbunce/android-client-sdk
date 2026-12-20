package com.launchdarkly.sdk.clientcore;

import java.util.Collection;
import java.util.Map;

/**
 * The key-value storage an SDK provides for cached flags, the context index and generated anonymous
 * keys. Each SDK adapts its public {@code PersistentDataStore} to this, so core never names an SDK's
 * types. Internal: not part of either SDK's public API.
 * <p>
 * Implementations may throw unchecked exceptions; {@link ClientStorage} catches and logs them.
 */
public interface KeyValueStore {
    /** @return the value, or null if there is none */
    String getValue(String storeNamespace, String key);

    /** Stores a value, or removes it when {@code value} is null. */
    void setValue(String storeNamespace, String key, String value);

    /** Stores or removes several values at once; a null value removes its key. */
    void setValues(String storeNamespace, Map<String, String> keysAndValues);

    /** @return the keys in a namespace */
    Collection<String> getKeys(String storeNamespace);

    /** @return every namespace that has data */
    Collection<String> getAllNamespaces();

    /** Removes everything in a namespace; {@code fullyDelete} also removes the namespace itself. */
    void clear(String storeNamespace, boolean fullyDelete);
}
