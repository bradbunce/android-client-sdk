package com.launchdarkly.sdk.clientcore;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.ContextKind;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.json.JsonSerialization;
import com.launchdarkly.sdk.json.SerializationException;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reads and writes what a client-side SDK keeps in its {@link KeyValueStore}, and decides which
 * namespaces and keys hold it. Every store call is caught: a failing store is logged once, and then
 * treated as having no data. Internal: not part of either SDK's public API.
 * <p>
 * The layout is the Android SDK's, which apps already have on disk:
 * <ul>
 *   <li>namespace {@code LaunchDarkly}: {@code anonKey_<kind>}, the generated key for each anonymous
 *   context kind, shared by all environments</li>
 *   <li>namespace {@code LaunchDarkly_<hash of the mobile key>}, one per environment:
 *   {@code index}, the {@link ContextIndex}; {@code flags_<context id>}, a context's flags;
 *   {@code contextFingerprint_<context id>}, a hash of the whole context those flags were for</li>
 * </ul>
 * A context id is {@link #contextId(LDContext)}, a hash of the context's fully qualified key.
 */
public final class ClientStorage {
    /** The namespace for data shared by all environments. */
    public static final String GLOBAL_NAMESPACE = "LaunchDarkly";
    private static final String NAMESPACE_PREFIX = "LaunchDarkly_";
    private static final String ANON_CONTEXT_KEY_PREFIX = "anonKey_";
    private static final String ENVIRONMENT_METADATA_KEY = "index";
    private static final String ENVIRONMENT_CONTEXT_DATA_KEY_PREFIX = "flags_";
    private static final String ENVIRONMENT_CONTEXT_FINGERPRINT_KEY_PREFIX = "contextFingerprint_";

    private final KeyValueStore store;
    private final LDLogger logger;
    private final Object storeLock = new Object();
    private final Map<ContextKind, String> generatedKeysCache = new HashMap<>();
    private final AtomicBoolean loggedStorageError = new AtomicBoolean(false);

    public ClientStorage(KeyValueStore store, LDLogger logger) {
        this.store = store;
        this.logger = logger;
    }

    /** @return the namespace for one environment's data */
    public static String environmentNamespace(String mobileKey) {
        return NAMESPACE_PREFIX + Digests.sha256Base64Url(mobileKey);
    }

    /** @return the id a context's stored data is filed under: a hash of its fully qualified key */
    public static String contextId(LDContext context) {
        return Digests.sha256Base64Url(context.getFullyQualifiedKey());
    }

    /** @return a hash of the whole context, all attributes included */
    public static String contextFingerprint(LDContext context) {
        return Digests.sha256Base64Url(JsonSerialization.serialize(context));
    }

    /** @return the storage for one environment */
    public EnvironmentStorage forEnvironment(String mobileKey) {
        return new EnvironmentStorage(environmentNamespace(mobileKey));
    }

    /**
     * Returns the generated key for an anonymous context kind, generating and storing one if there is
     * none. Generated keys belong to the device and the context kind, not to an environment.
     *
     * @param contextKind a context kind
     * @return the key; never null
     */
    public String getOrGenerateContextKey(ContextKind contextKind) {
        synchronized (generatedKeysCache) {
            String cachedKey = generatedKeysCache.get(contextKind);
            if (cachedKey != null) {
                return cachedKey;
            }
            String persistedKey = getValue(GLOBAL_NAMESPACE, ANON_CONTEXT_KEY_PREFIX + contextKind.toString());
            if (persistedKey != null) {
                generatedKeysCache.put(contextKind, persistedKey);
                return persistedKey;
            }
            String generatedKey = UUID.randomUUID().toString();
            generatedKeysCache.put(contextKind, generatedKey);
            logger.info("Did not find a generated key for context kind \"{}\". Generating a new one: {}",
                    contextKind, generatedKey);
            // Written on the calling thread, as the Android SDK always has: its code meant to write on
            // another thread, but called Thread.run() instead of start().
            setValue(GLOBAL_NAMESPACE, ANON_CONTEXT_KEY_PREFIX + contextKind.toString(), generatedKey);
            return generatedKey;
        }
    }

    /**
     * Stores a generated key for an anonymous context kind, as when migrating an older SDK's key.
     *
     * @param contextKind a context kind
     * @param key the key
     */
    public void setGeneratedContextKey(ContextKind contextKind, String key) {
        setValue(GLOBAL_NAMESPACE, ANON_CONTEXT_KEY_PREFIX + contextKind.toString(), key);
    }

    /** @return the value, or null if there is none or the store failed */
    public String getValue(String namespace, String key) {
        try {
            synchronized (storeLock) {
                return store.getValue(namespace, key);
            }
        } catch (Exception e) {
            maybeLogStoreError(e);
            return null;
        }
    }

    /** Stores a value, or removes it when {@code value} is null; a store failure is logged. */
    public void setValue(String namespace, String key, String value) {
        try {
            synchronized (storeLock) {
                store.setValue(namespace, key, value);
            }
        } catch (Exception e) {
            maybeLogStoreError(e);
        }
    }

    /** Stores or removes several values at once; a store failure is logged. */
    public void setValues(String namespace, Map<String, String> keysAndValues) {
        try {
            synchronized (storeLock) {
                store.setValues(namespace, keysAndValues);
            }
        } catch (Exception e) {
            maybeLogStoreError(e);
        }
    }

    private void maybeLogStoreError(Exception e) {
        if (loggedStorageError.getAndSet(true)) {
            return;
        }
        LogHelpers.logExceptionAtErrorLevel(logger, e, "Failure in persistent data store");
    }

    /** The data one environment keeps: cached flags per context, and the index of those contexts. */
    public final class EnvironmentStorage {
        private final String namespace;

        private EnvironmentStorage(String namespace) {
            this.namespace = namespace;
        }

        /** @return this environment's namespace */
        public String getNamespace() {
            return namespace;
        }

        /**
         * @param contextId a {@link ClientStorage#contextId(LDContext) context id}
         * @return the context's stored flags as the SDK serialized them, or null if there are none
         */
        public String getContextData(String contextId) {
            return ClientStorage.this.getValue(namespace, keyForContextId(contextId));
        }

        /**
         * Stores a context's flags, replacing any earlier ones, with the fingerprint of the context they
         * are for.
         *
         * @param contextId   a {@link ClientStorage#contextId(LDContext) context id}
         * @param fingerprint the context's {@link ClientStorage#contextFingerprint(LDContext) fingerprint}
         * @param flagsJson   the flags, as the SDK serializes them
         */
        public void setContextData(String contextId, String fingerprint, String flagsJson) {
            ClientStorage.this.setValue(namespace, keyForContextId(contextId), flagsJson);
            ClientStorage.this.setValue(namespace, keyForContextFingerprint(contextId), fingerprint);
        }

        /** Removes a context's stored flags and fingerprint. */
        public void removeContextData(String contextId) {
            ClientStorage.this.setValue(namespace, keyForContextId(contextId), null);
            ClientStorage.this.setValue(namespace, keyForContextFingerprint(contextId), null);
        }

        /**
         * @return the contexts that have stored flags; never null, and empty if there are none or the
         *         stored index is unreadable
         */
        public ContextIndex getIndex() {
            String serializedData = ClientStorage.this.getValue(namespace, ENVIRONMENT_METADATA_KEY);
            if (serializedData == null) {
                return new ContextIndex();
            }
            try {
                return ContextIndex.fromJson(serializedData);
            } catch (SerializationException e) {
                return new ContextIndex();
            }
        }

        /** Replaces the index of contexts that have stored flags. */
        public void setIndex(ContextIndex contextIndex) {
            ClientStorage.this.setValue(namespace, ENVIRONMENT_METADATA_KEY, contextIndex.toJson());
        }

        /**
         * @param contextId   a {@link ClientStorage#contextId(LDContext) context id}
         * @param fingerprint the context's fingerprint
         * @return when the context's flags were last stored, in epoch milliseconds, or null if none are
         *         stored for a context with that fingerprint
         */
        public Long getLastUpdated(String contextId, String fingerprint) {
            String storedFingerprint = ClientStorage.this.getValue(namespace, keyForContextFingerprint(contextId));
            if (!Objects.equals(storedFingerprint, fingerprint)) {
                return null;
            }
            for (ContextIndex.IndexEntry entry : getIndex().data) {
                if (entry.contextId.equals(contextId)) {
                    return entry.timestamp;
                }
            }
            return null;
        }

        /** @return another value in this environment's namespace, or null */
        public String getValue(String key) {
            return ClientStorage.this.getValue(namespace, key);
        }

        /** Stores or removes other values in this environment's namespace. */
        public void setValues(Map<String, String> keysAndValues) {
            ClientStorage.this.setValues(namespace, keysAndValues);
        }

        private String keyForContextId(String contextId) {
            return ENVIRONMENT_CONTEXT_DATA_KEY_PREFIX + contextId;
        }

        private String keyForContextFingerprint(String contextId) {
            return ENVIRONMENT_CONTEXT_FINGERPRINT_KEY_PREFIX + contextId;
        }
    }
}
