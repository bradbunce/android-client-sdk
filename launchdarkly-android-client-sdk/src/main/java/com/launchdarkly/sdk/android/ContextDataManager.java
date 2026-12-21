package com.launchdarkly.sdk.android;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.LDValue;
import com.launchdarkly.sdk.android.DataModel.Flag;
import com.launchdarkly.sdk.android.subsystems.Callback;
import com.launchdarkly.sdk.android.subsystems.ClientContext;
import com.launchdarkly.sdk.android.subsystems.TransactionalDataStore;
import com.launchdarkly.sdk.clientcore.FlagStore;
import com.launchdarkly.sdk.fdv2.ChangeSet;
import com.launchdarkly.sdk.fdv2.Selector;
import com.launchdarkly.sdk.json.SerializationException;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The component that maintains the state of the current context and last known flag values, syncs
 * it with persistent storage if persistent storage is enabled, and notifies any relevant listeners
 * when flags change.
 * <p>
 * Flag operations are done against an in-memory cache. The cache is loaded and deserialized from
 * persistent storage only when the context changes; any updates cause it to be reserialized and
 * rewritten to storage.
 * <p>
 * This component also manages update versioning and deleted item placeholders. It filters out any
 * deleted item placeholders when querying flags, so the rest of the SDK does not need to know about
 * them; they are only relevant in the update versioning logic.
 * <p>
 * No Android APIs are called directly from this component; data storage is done via whatever
 * implementation of PersistentDataStore was used to create the PersistentDataStoreWrapper, and
 * deferred listener calls are done via the {@link TaskExecutor} abstraction.
 * <p>
 * The flag state, versioning and storage live in java-client-core's {@link FlagStore}; this class adds
 * Android's flag model, its flag change listeners and the context switch listener.
 */
final class ContextDataManager {
    private final FlagStore<Flag> store;
    private final TaskExecutor taskExecutor;
    private final ConcurrentHashMap<String, Set<FeatureFlagChangeListener>> listeners =
            new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<LDAllFlagsListener> allFlagsListeners =
            new CopyOnWriteArrayList<>();

    @Nullable private volatile ContextSwitchListener contextSwitchListener;
    private final LDLogger logger;

    @NonNull private volatile ContextDataManagerView currentView;

    /**
     * @param skipCacheLoad true when an FDv2 cache initializer will handle loading cached
     *                      flags as the first step in the initializer chain, making the
     *                      cache load in {@link #switchToContext} redundant
     */
    ContextDataManager(
            @NonNull ClientContext clientContext,
            @NonNull PersistentDataStoreWrapper.PerEnvironmentData environmentStore,
            int maxCachedContexts,
            boolean skipCacheLoad
    ) {
        this.taskExecutor = ClientContextImpl.get(clientContext).getTaskExecutor();
        this.logger = clientContext.getBaseLogger();
        this.store = new FlagStore<>(FLAG_MODEL, environmentStore.getEnvironmentStorage(),
                maxCachedContexts, logger, this::onUpdate);
        this.currentView = new ContextDataManagerView(store.getCurrentView());
        switchToContext(clientContext.getEvaluationContext(), skipCacheLoad, LDUtil.noOpCallback());
    }

    /**
     * Switches to providing flag data for the provided context.
     * <p>
     * If the context provided is different than the current context, the previous
     * {@link ContextDataManagerView} is invalidated, a new view is created, stored flag
     * data is loaded (if available and {@code skipCacheLoad} is false), and the registered
     * {@link ContextSwitchListener} is notified with the new context, view, and completion
     * callback.
     * <p>
     * If the context is the same as the current context, the callback is completed
     * immediately with success.
     *
     * @param context       the context to switch to
     * @param skipCacheLoad true to skip loading cached data from the persistent store here
     *                      (FDv2: cache initializer loads it); the listener and completion
     *                      callback are still invoked
     * @param onCompletion  callback for when downstream work is complete
     */
    public void switchToContext(@NonNull LDContext context, boolean skipCacheLoad, @NonNull Callback<Void> onCompletion) {
        FlagStore<Flag>.View view = store.switchContext(context, skipCacheLoad);
        if (view == null) {
            onCompletion.onSuccess(null);
            return;
        }
        ContextDataManagerView newView = new ContextDataManagerView(view);
        currentView = newView;

        // At the time of writing this, we only needed one listener (the ConnectivityManager) and the
        // code was simpler to support a single listener.  If you need to support multiple listeners,
        // you must consider how to handle the onComplete callback being send to many listeners.
        ContextSwitchListener listener = contextSwitchListener;
        if (listener != null) {
            listener.onContextChanged(context, newView, onCompletion);
        } else {
            onCompletion.onSuccess(null);
        }
    }

    /**
     * Sets the listener that will be notified on every context switch. The listener
     * is immediately called with the current context and view (with a no-op callback)
     * so it can initialize its state.
     *
     * @param listener the listener to set
     */
    public void setContextSwitchListener(@NonNull ContextSwitchListener listener) {
        this.contextSwitchListener = listener;
        listener.onContextChanged(store.getCurrentContext(), currentView, LDUtil.noOpCallback());
    }

    public void removeContextSwitchListener() {
        this.contextSwitchListener = null;
    }

    /**
     * Replaces the current flag data and updates the "current context" state. The context is added
     * to the list of stored contexts-- evicting old context data if necessary.
     *
     * @param context the new context
     * @param newData the new flag data
     */
    @VisibleForTesting
    void initData(
            @NonNull LDContext context,
            @NonNull EnvironmentData newData
    ) {
        // init data is called in the FDv1 path, which does not have a selector
        store.init(context, newData.getAll());
    }

    /**
     * Attempts to get a flag by key from the current flags. This always uses the in-memory cache,
     * not persistent storage.
     *
     * @param key the flag key
     * @return the flag; null if not found, or if deleted (will never return a deleted placeholder)
     */
    public @Nullable Flag getNonDeletedFlag(@NonNull String key) {
        return store.getNonDeletedFlag(key);
    }

    /**
     * @return true if the flags are a full data set for the current context, from LaunchDarkly, the
     *         cache or bootstrap data, rather than none or the previous context's
     */
    public boolean hasData() {
        return store.hasData();
    }

    /**
     * Returns all current non-deleted flags. This always uses the in-memory cache, not persistent
     * storage.
     *
     * @return
     */
    public @NonNull EnvironmentData getAllNonDeleted() {
        return EnvironmentData.usingExistingFlagsMap(store.getAllNonDeleted());
    }

    /**
     * Attempts to update or insert a flag.
     * <p>
     * This implements the usual versioning logic for updates: the update only succeeds if the
     * version is greater than the version of any current data for the same key. If successful,
     * it also updates persistent storage. Therefore {@link com.launchdarkly.sdk.android.subsystems.PersistentDataStore}
     * implementations do not need to implement their own version checking.
     * <p>
     * Listeners are told even when the value didn't change: making that conditional might uncover
     * bugs in customer code that relies on it.
     *
     * @param flag the updated flag data or deleted item placeholder
     * @return true if the update was done; false if it was not done
     */
    @VisibleForTesting
    boolean upsert(@NonNull LDContext context, @NonNull Flag flag) {
        return store.upsert(context, flag.getKey(), flag);
    }

    @VisibleForTesting
    void apply(@NonNull LDContext context, @NonNull ChangeSet<Map<String, Flag>> changeSet) {
        store.apply(context, changeSet);
    }

    @VisibleForTesting
    @NonNull
    Selector getSelector() {
        return store.getSelector();
    }

    public void registerListener(String key, FeatureFlagChangeListener listener) {
        Map<FeatureFlagChangeListener, Boolean> backingMap = new ConcurrentHashMap<>();
        Set<FeatureFlagChangeListener> newSet = Collections.newSetFromMap(backingMap);
        newSet.add(listener);
        Set<FeatureFlagChangeListener> oldSet = listeners.putIfAbsent(key, newSet);
        if (oldSet != null) {
            oldSet.add(listener);
            logger.debug("Added listener. Total count: [{}]", oldSet.size());
        } else {
            logger.debug("Added listener. Total count: 1");
        }
    }

    public void unregisterListener(String key, FeatureFlagChangeListener listener) {
        Set<FeatureFlagChangeListener> keySet = listeners.get(key);
        if (keySet != null) {
            boolean removed = keySet.remove(listener);
            if (removed) {
                logger.debug("Removing listener for key: [{}]", key);
            }
        }
    }

    public void registerAllFlagsListener(LDAllFlagsListener listener) {
        allFlagsListeners.add(listener);
    }

    public void unregisterAllFlagsListener(LDAllFlagsListener listener) {
        allFlagsListeners.remove(listener);
    }

    public Collection<FeatureFlagChangeListener> getListenersByKey(String key) {
        Set<FeatureFlagChangeListener> res = listeners.get(key);
        return res == null ? new HashSet<>() : res;
    }

    /**
     * Attempts to retrieve data for the specified context, if any, from the persistent store. This
     * does not affect the current context/flags state.
     *
     * @param context the context
     * @return that context's {@link EnvironmentData} from the persistent store, or null if none
     */
    @VisibleForTesting
    public @Nullable EnvironmentData getStoredData(LDContext context) {
        Map<String, Flag> stored = store.getStoredData(context);
        return stored == null ? null : EnvironmentData.usingExistingFlagsMap(stored);
    }

    private void onUpdate(FlagStore.Update<Flag> update) {
        // A full update reports the flags whose value changed; an upsert or a partial update reports
        // every flag it wrote.
        notifyAllFlagsListeners(update.getKeys());
        notifyFlagListeners(update.getKeys());
    }

    private void notifyFlagListeners(Collection<String> updatedFlagKeys) {
        if (updatedFlagKeys == null || updatedFlagKeys.isEmpty()) {
            return;
        }
        final Map<String, Set<FeatureFlagChangeListener>> listenersToCall = new HashMap<>();
        for (String flagKey: updatedFlagKeys) {

            // TODO: SDK-1040. This conditional is a short term mitigation for a rare issue where a
            // null flag key is encountered.
            if (flagKey == null) {
                continue;
            }

            Set<FeatureFlagChangeListener> flagListeners = listeners.get(flagKey);
            if (flagListeners != null && !flagListeners.isEmpty()) {
                listenersToCall.put(flagKey, flagListeners);
            }
        }
        if (listenersToCall.isEmpty()) {
            return;
        }

        // We make sure to call listener callbacks on the main thread, as we consistently did so in
        // the past by virtue of using SharedPreferences to implement the callbacks.
        taskExecutor.executeOnMainThread(() -> {
            for (Map.Entry<String, Set<FeatureFlagChangeListener>> flagListeners: listenersToCall.entrySet()) {
                for (FeatureFlagChangeListener listener: flagListeners.getValue()) {
                    listener.onFeatureFlagChange(flagListeners.getKey());
                }
            }
        });
    }

    private void notifyAllFlagsListeners(Collection<String> updatedFlagKeys) {
        if (updatedFlagKeys == null || updatedFlagKeys.isEmpty() || allFlagsListeners.isEmpty()) {
            return;
        }
        List<String> keysAsList = new ArrayList<>(updatedFlagKeys);
        taskExecutor.executeOnMainThread(() -> {
            for (LDAllFlagsListener listener: allFlagsListeners) {
                listener.onChange(keysAsList);
            }
        });
    }

    /** Android's flags, as core's {@link FlagStore} sees them. */
    private static final FlagStore.FlagModel<Flag> FLAG_MODEL = new FlagStore.FlagModel<Flag>() {
        @Override
        public int getVersion(Flag flag) {
            return flag.getVersion();
        }

        @Override
        public boolean isDeleted(Flag flag) {
            return flag.isDeleted();
        }

        @Override
        public LDValue getValue(Flag flag) {
            return flag.getValue();
        }

        @Override
        public String serialize(Map<String, Flag> flags) {
            return EnvironmentData.usingExistingFlagsMap(flags).toJson();
        }

        @Override
        public Map<String, Flag> deserialize(String json) throws SerializationException {
            return EnvironmentData.fromJson(json).getAll();
        }
    };

    /**
     * Listener interface for context switch events.
     * <p>
     * Implementations receive notifications when the managed context changes. Each
     * notification includes the new context, a valid {@link ContextDataManagerView}
     * scoped to that context, and a completion callback.
     * <p>
     * {@link #onContextChanged} is also called immediately when a listener is registered
     * via {@link ContextDataManager#setContextSwitchListener}, with the current
     * context and view (and a no-op callback). This allows late-registering listeners
     * to receive the current state without a separate interaction.
     */
    interface ContextSwitchListener {
        /**
         * Called when the managed context changes, or immediately when listener is
         * registered, with the current context and view.
         *
         * @param context      the new (or current) evaluation context
         * @param view         a valid {@link ContextDataManagerView} scoped to this context;
         *                     any previously issued views have already been invalidated
         * @param onCompletion callback to invoke when the downstream work triggered by
         *                     this context switch is complete; a no-op callback at
         *                     registration time
         */
        void onContextChanged(
                @NonNull LDContext context,
                @NonNull ContextDataManagerView view,
                @NonNull Callback<Void> onCompletion
        );
    }

    /**
     * A scoped, invalidatable view of {@link ContextDataManager} that gates all data
     * operations through the enclosing ContextDataManager's locking protections.
     * <p>
     * Each time the managed context changes, the previous view is permanently invalidated
     * and a new view is created. Once invalidated, all write operations become no-ops and
     * {@link #getSelector()} returns {@link Selector#EMPTY}. This prevents old data sources
     * (which may still be running asynchronously after a context switch) from writing stale
     * data or reading selectors that belong to a different context.
     * <p>
     * It wraps a core {@link FlagStore.View}, which does the gating.
     */
    final class ContextDataManagerView implements TransactionalDataStore, SelectorSource {
        private final FlagStore<Flag>.View view;

        ContextDataManagerView(FlagStore<Flag>.View view) {
            this.view = view;
        }

        void invalidate() {
            view.invalidate();
        }

        public void init(@NonNull LDContext context, @NonNull Map<String, Flag> items) {
            view.init(context, items);
        }

        public boolean upsert(@NonNull LDContext context, @NonNull Flag flag) {
            return view.upsert(context, flag.getKey(), flag);
        }

        @Override
        public void apply(@NonNull LDContext context, @NonNull ChangeSet<Map<String, Flag>> changeSet) {
            view.apply(context, changeSet);
        }

        @Override
        @NonNull
        public Selector getSelector() {
            return view.getSelector();
        }
    }
}
