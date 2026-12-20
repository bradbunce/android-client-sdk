package com.launchdarkly.sdk.android;

import static com.launchdarkly.sdk.internal.GsonHelpers.gsonInstance;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.ContextKind;
import com.launchdarkly.sdk.android.subsystems.PersistentDataStore;
import com.launchdarkly.sdk.clientcore.ClientStorage;
import com.launchdarkly.sdk.clientcore.ContextIndex;
import com.launchdarkly.sdk.clientcore.KeyValueStore;
import com.launchdarkly.sdk.json.SerializationException;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/**
 * A facade over some implementation of {@link PersistentDataStore}, which adds behavior that
 * should be the same for all implementations, such as the specific data keys we use, the logging
 * of errors, and how data is serialized and deserialized. This allows {@link FlagStoreManager} (and
 * other parts of the SDK that may need to access persistent storage) to be written in a clearer way
 * without embedding many implementation details.
 * <p>
 * See {@link PersistentDataStore} for the rules about what namespaces and keys we can use. It is
 * {@code PersistentDataStoreWrapper}'s responsibility to follow those rules. We are OK as long as
 * we use base64url-encoding for all variables such as context key and mobile key, and use only
 * characters from the base64url set (A-Z, a-z, 0-9, -, and _) for other namespace/key components.
 * <p>
 * Higher-level tasks such as enforcing the "maximum number of cached contexts" limit, coordinating
 * changes to the flag data with changes to the context index, and notifying flag change listeners,
 * are implemented in {@link FlagStoreManager}.
 * <p>
 * All operations of {@link PersistentDataStoreWrapper} and {@link PersistentDataStoreWrapper.PerEnvironmentData}
 * have the following error-handling behavior: if the underlying data store throws an exception,
 * the wrapper catches and logs it, and the operation is a no-op (if it was a setter) or returns
 * null (if it was a getter).
 * <p>
 * The keys, logging and storage rules live in java-client-core's {@link ClientStorage}; this class
 * adds what is Android's own: {@link EnvironmentData} for flags, and the saved connection status.
 */
final class PersistentDataStoreWrapper {
    static class SavedConnectionInfo {
        final Long lastSuccessTime;
        final Long lastFailureTime;
        final LDFailure lastFailure;

        SavedConnectionInfo(Long lastSuccessTime, Long lastFailureTime, LDFailure lastFailure) {
            this.lastSuccessTime = lastSuccessTime;
            this.lastFailureTime = lastFailureTime;
            this.lastFailure = lastFailure;
        }
    }

    private static final String ENVIRONMENT_LAST_SUCCESS_TIME_KEY = "lastSuccessfulConnection";
    private static final String ENVIRONMENT_LAST_FAILURE_TIME_KEY = "lastFailedConnection";
    private static final String ENVIRONMENT_LAST_FAILURE_KEY = "lastFailure";

    private final ClientStorage storage;

    public PersistentDataStoreWrapper(
            PersistentDataStore persistentStore,
            LDLogger logger
    ) {
        this.storage = new ClientStorage(asKeyValueStore(persistentStore), logger);
    }

    /** @return the core storage this wraps */
    ClientStorage getClientStorage() {
        return storage;
    }

    /**
     * Returns a {@link PerEnvironmentData} instance for accessing environment-specific storage.
     * The other top-level {@link PersistentDataStoreWrapper} methods are for the few things that
     * are not environment-specific.
     *
     * @param mobileKey the mobile key
     * @return a data access object
     */
    public PerEnvironmentData perEnvironmentData(String mobileKey) {
        return new PerEnvironmentData(mobileKey);
    }

    /**
     * Returns the cached generated key if one exists or generates and saves a key for the
     * specified context kind.  This is not in {@link PerEnvironmentData} because these generated
     * keys are per device+context kind, not per environment.
     *
     * @param contextKind a context kind
     * @return the cached key, or null if there is none
     */
    public String getOrGenerateContextKey(ContextKind contextKind) {
        return storage.getOrGenerateContextKey(contextKind);
    }

    /**
     * Stores a generated anonymous key for the specified context kind (used when
     * {@link LDConfig.Builder#generateAnonymousKeys(boolean)} is enabled). This is not in
     * {@link PerEnvironmentData} because these generated keys are per device+context kind, not
     * per environment.
     *
     * @param contextKind a context kind
     * @param key the generated key
     */
    public void setGeneratedContextKey(ContextKind contextKind, String key) {
        storage.setGeneratedContextKey(contextKind, key);
    }

    /**
     * Read-only view of per-environment flag data. This is the subset of
     * {@link PerEnvironmentData} needed by the FDv2 cache initializer.
     */
    interface ReadOnlyPerEnvironmentData {
        /**
         * Returns the stored flag data, if any, for a specific context.
         *
         * @param hashedContextId the hashed canonical key of the context
         * @return the {@link EnvironmentData}, or null if not found
         */
        @Nullable
        EnvironmentData getContextData(String hashedContextId);
    }

    /**
     * Provides access to stored data that is specific to a single environment. This object is
     * returned by {@link PersistentDataStoreWrapper#perEnvironmentData(String)}.
     */
    final class PerEnvironmentData implements ReadOnlyPerEnvironmentData {
        private final ClientStorage.EnvironmentStorage env;

        PerEnvironmentData(String mobileKey) {
            this.env = storage.forEnvironment(mobileKey);
        }

        /** @return the core storage for this environment */
        ClientStorage.EnvironmentStorage getEnvironmentStorage() {
            return env;
        }

        /**
         * Returns the stored flag data, if any, for a specific context.
         *
         * @param hashedContextId the hashed canonical key of the context
         * @return the {@link EnvironmentData}, or null if not found
         */
        public EnvironmentData getContextData(String hashedContextId) {
            String serializedData = env.getContextData(hashedContextId);
            try {
                return serializedData == null ? null : EnvironmentData.fromJson(serializedData);
            } catch (SerializationException e) {
                return null;
            }
        }

        /**
         * Stores flag data for a specific context, overwriting any previous data for that context.
         *
         * @param hashedContextId the hashed canonical key of the context
         * @param fingerprint that is unique for the given context and considers all attributes as part of its calculation
         * @param allData the flag data
         */
        public void setContextData(String hashedContextId, String fingerprint, EnvironmentData allData) {
            env.setContextData(hashedContextId, fingerprint, allData.toJson());
        }

        /**
         * Removes the stored flag data, if any, for a specific context.
         *
         * @param hashedContextId the hashed canonical key of the context
         */
        public void removeContextData(String hashedContextId) {
            env.removeContextData(hashedContextId);
        }

        /**
         * Retrieves the list of contexts that have stored flag data for this environment.
         *
         * @return a {@link ContextIndex} (never null; will be empty if none have been stored, or
         *         if the stored index can't be read)
         */
        @NonNull
        public ContextIndex getIndex() {
            return env.getIndex();
        }

        /**
         * Updates the list of contexts that have stored flag data for this environment.
         *
         * @param contextIndex the context index
         */
        public void setIndex(@NonNull ContextIndex contextIndex) {
            env.setIndex(contextIndex);
        }

        /**
         * @param hashedContextId the hashed canonical key of the context
         * @param fingerprint that is unique for the given context and considers all attributes as part of its calculation
         * @return the timestamp in millis that the context data was last updated, null if no data is stored for the fingerprint
         */
        @Nullable
        public Long getLastUpdated(String hashedContextId, String fingerprint) {
            return env.getLastUpdated(hashedContextId, fingerprint);
        }

        /**
         * Retrieves stored connection status properties.
         *
         * @return a {@link SavedConnectionInfo} (never null; will be empty if none was stored)
         */
        @NonNull
        public SavedConnectionInfo getConnectionInfo() {
            Long lastSuccessTime = tryGetValueAsLong(ENVIRONMENT_LAST_SUCCESS_TIME_KEY);
            Long lastFailureTime = tryGetValueAsLong(ENVIRONMENT_LAST_FAILURE_TIME_KEY);
            String lastFailureJson = env.getValue(ENVIRONMENT_LAST_FAILURE_KEY);
            LDFailure lastFailure = null;
            if (lastFailureJson != null) {
                try {
                    lastFailure = gsonInstance().fromJson(lastFailureJson, LDFailure.class);
                } catch (Exception e) {}
            }
            return new SavedConnectionInfo(lastSuccessTime, lastFailureTime, lastFailure);
        }

        /**
         * Updates the stored connection status properties
         *
         * @param connectionInfo a {@link SavedConnectionInfo}
         */
        public void setConnectionInfo(@NonNull SavedConnectionInfo connectionInfo) {
            Map<String, String> updates = new HashMap<>();
            updates.put(ENVIRONMENT_LAST_SUCCESS_TIME_KEY,
                    connectionInfo.lastSuccessTime == null ? null : String.valueOf(connectionInfo.lastSuccessTime));
            updates.put(ENVIRONMENT_LAST_FAILURE_TIME_KEY,
                    connectionInfo.lastFailureTime == null ? null : String.valueOf(connectionInfo.lastFailureTime));
            updates.put(ENVIRONMENT_LAST_FAILURE_KEY,
                    connectionInfo.lastFailure == null ? null : gsonInstance().toJson(connectionInfo.lastFailure));
            env.setValues(updates);
        }

        private Long tryGetValueAsLong(String key) {
            String value = env.getValue(key);
            if (value == null) {
                return null;
            }
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }

    private static KeyValueStore asKeyValueStore(PersistentDataStore store) {
        return new KeyValueStore() {
            @Override
            public String getValue(String storeNamespace, String key) {
                return store.getValue(storeNamespace, key);
            }

            @Override
            public void setValue(String storeNamespace, String key, String value) {
                store.setValue(storeNamespace, key, value);
            }

            @Override
            public void setValues(String storeNamespace, Map<String, String> keysAndValues) {
                store.setValues(storeNamespace, keysAndValues);
            }

            @Override
            public Collection<String> getKeys(String storeNamespace) {
                return store.getKeys(storeNamespace);
            }

            @Override
            public Collection<String> getAllNamespaces() {
                return store.getAllNamespaces();
            }

            @Override
            public void clear(String storeNamespace, boolean fullyDelete) {
                store.clear(storeNamespace, fullyDelete);
            }
        };
    }
}
