package com.launchdarkly.sdk.clientcore;

import com.launchdarkly.logging.LDLogLevel;
import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.LDValue;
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

/**
 * The flags of the current context, in memory and in {@link ClientStorage}: which context is current,
 * its flags (deleted-flag placeholders included), the FDv2 selector they came with, and the index of
 * contexts with stored flags, whose least recently used ones are evicted beyond a limit. Internal: not
 * part of either SDK's public API.
 * <p>
 * Each SDK keeps its own flag model, through {@link FlagModel}, and its own flag change listeners: every
 * change goes to one {@link UpdateListener}, which decides whom to tell.
 * <p>
 * Data sources write through a {@link View}, which a context switch invalidates, so a source still running
 * for the previous context can neither write its data nor read its selector.
 *
 * @param <F> the SDK's flag type
 */
public final class FlagStore<F> {
    /** What the store needs to know about an SDK's flags. Keys come from the maps that hold them. */
    public interface FlagModel<F> {
        /** @return the version that decides whether an upsert replaces a flag */
        int getVersion(F flag);

        /** @return true if this is a placeholder for a deleted flag */
        boolean isDeleted(F flag);

        /** @return the flag's value; never null */
        LDValue getValue(F flag);

        /** @return the flags as the SDK stores them */
        String serialize(Map<String, F> flags);

        /**
         * @return the flags the SDK stored
         * @throws SerializationException if the JSON is not such flags
         */
        Map<String, F> deserialize(String json) throws SerializationException;
    }

    /** One change to the current context's flags. */
    public static final class Update<F> {
        private final boolean full;
        private final Map<String, F> before;
        private final Map<String, F> after;
        private final Collection<String> keys;

        Update(boolean full, Map<String, F> before, Map<String, F> after, Collection<String> keys) {
            this.full = full;
            this.before = before;
            this.after = after;
            this.keys = keys;
        }

        /** @return true if every flag was replaced; false for a partial update or one flag's upsert */
        public boolean isFull() {
            return full;
        }

        /** @return the flags before the change; unmodifiable */
        public Map<String, F> getBefore() {
            return before;
        }

        /** @return the flags after the change; unmodifiable */
        public Map<String, F> getAfter() {
            return after;
        }

        /**
         * @return for a full update, the keys of flags that are new, gone, or have a different value; for a
         *         partial update or an upsert, every key it wrote, whether or not the value changed
         */
        public Collection<String> getKeys() {
            return keys;
        }
    }

    /**
     * Told about every change, on the thread that made it. A change made through a {@link FlagStore.View} is
     * reported while the store's lock is held, so a listener must not block, and should hand calls to
     * application code to another thread.
     */
    public interface UpdateListener<F> {
        void onUpdate(Update<F> update);
    }

    private final FlagModel<F> model;
    private final ClientStorage.EnvironmentStorage environmentStore;
    private final int maxCachedContexts;
    private final LDLogger logger;
    private final UpdateListener<F> updateListener;

    /** Guards the context, the flags, the selector, the index and persistence. */
    private final Object lock = new Object();

    private volatile LDContext currentContext;
    private volatile Map<String, F> flags = Collections.emptyMap();
    // Whether the flags are a full data set for the current context, rather than none or the previous
    // context's: what tells an evaluation of an unknown flag CLIENT_NOT_READY from FLAG_NOT_FOUND.
    private volatile boolean hasData;
    private volatile ContextIndex index;
    private volatile View currentView;
    /** From the last change set that carried one; in memory only, not stored. */
    private Selector currentSelector = Selector.EMPTY;

    /**
     * Starts with no current context; {@link #switchContext} sets one.
     *
     * @param model             the SDK's flag model
     * @param environmentStore  the storage of the SDK's environment
     * @param maxCachedContexts how many contexts' flags to keep stored; negative for no limit
     * @param logger            a logger
     * @param updateListener    told about every change
     */
    public FlagStore(
            FlagModel<F> model,
            ClientStorage.EnvironmentStorage environmentStore,
            int maxCachedContexts,
            LDLogger logger,
            UpdateListener<F> updateListener
    ) {
        this.model = model;
        this.environmentStore = environmentStore;
        this.index = environmentStore.getIndex();
        this.maxCachedContexts = maxCachedContexts;
        this.logger = logger;
        this.updateListener = updateListener;
        this.currentView = new View();
    }

    /**
     * Makes a context current. If it differs from the current one, the previous {@link View} is
     * invalidated, the selector is cleared, and the context's stored flags, if any, are loaded unless
     * {@code skipCacheLoad} is set (in FDv2 a cache initializer loads them instead). Without stored flags,
     * the previous context's flags stay until a data source replaces them.
     *
     * @param context       the context
     * @param skipCacheLoad true to leave loading stored flags to the caller
     * @return the new view, or null if the context is already current
     */
    public View switchContext(LDContext context, boolean skipCacheLoad) {
        return switchContext(context, skipCacheLoad, false);
    }

    /**
     * Like {@link #switchContext(LDContext, boolean)}, but {@code evenIfCurrent} starts over for the
     * current context too: a new view, an empty selector, and its stored flags loaded again. For an SDK
     * whose identify always restarts its data sources.
     *
     * @return the new view, or null if the context is already current and {@code evenIfCurrent} is false
     */
    public View switchContext(LDContext context, boolean skipCacheLoad, boolean evenIfCurrent) {
        View newView;
        synchronized (lock) {
            if (!evenIfCurrent && context.equals(currentContext)) {
                return null;
            }
            currentView.invalidate();
            currentContext = context;
            currentSelector = Selector.EMPTY;
            hasData = false;
            newView = new View();
            currentView = newView;
        }
        if (!skipCacheLoad) {
            Map<String, F> storedData = getStoredData(context);
            if (storedData == null) {
                logger.debug("No stored flag data is available for this context");
            } else {
                logger.debug("Using stored flag data for this context");
                applyFullData(context, Selector.EMPTY, storedData, false);
            }
        }
        return newView;
    }

    /**
     * @return true if the flags are a full data set for the current context, from LaunchDarkly, the cache or
     *         bootstrap data; false before any arrives, and again after a context switch until one does, even
     *         though the previous context's flags are still served meanwhile
     */
    public boolean hasData() {
        return hasData;
    }

    /** @return the current context, or null before the first {@link #switchContext} */
    public LDContext getCurrentContext() {
        return currentContext;
    }

    /** @return the view for the current context */
    public View getCurrentView() {
        return currentView;
    }

    /** @return a flag, or null if it is unknown or deleted */
    public F getNonDeletedFlag(String key) {
        F flag = flags.get(key);
        return flag == null || model.isDeleted(flag) ? null : flag;
    }

    /** @return every flag, deleted-flag placeholders included; unmodifiable */
    public Map<String, F> getAll() {
        return flags;
    }

    /** @return the flags that are not deleted; unmodifiable */
    public Map<String, F> getAllNonDeleted() {
        Map<String, F> data = flags;
        for (F f : data.values()) {
            if (model.isDeleted(f)) {
                // At least one is deleted, so copy the rest.
                Map<String, F> filtered = new HashMap<>();
                for (Map.Entry<String, F> e : data.entrySet()) {
                    if (!model.isDeleted(e.getValue())) {
                        filtered.put(e.getKey(), e.getValue());
                    }
                }
                return Collections.unmodifiableMap(filtered);
            }
        }
        return data;
    }

    /**
     * Reads a context's stored flags, without changing the current context or flags.
     *
     * @return the flags, or null if none are stored or they are unreadable
     */
    public Map<String, F> getStoredData(LDContext context) {
        String json = environmentStore.getContextData(ClientStorage.contextId(context));
        if (json == null) {
            return null;
        }
        try {
            return model.deserialize(json);
        } catch (SerializationException e) {
            return null;
        }
    }

    /**
     * Replaces all flags with a full data set from a source without a selector (FDv1), and stores them.
     *
     * @return false if the context is not current
     */
    public boolean init(LDContext context, Map<String, F> newFlags) {
        logger.debug("Initializing with new flag data for this context");
        return applyFullData(context, Selector.EMPTY, newFlags, true);
    }

    /**
     * Adds, updates or deletes (with a placeholder) one flag if its version is newer than the stored one's,
     * and stores the result.
     *
     * @return true if the flag was written
     */
    public boolean upsert(LDContext context, String key, F flag) {
        Update<F> update;
        synchronized (lock) {
            if (!context.equals(currentContext)) {
                return false;
            }
            F oldFlag = flags.get(key);
            if (oldFlag != null && model.getVersion(oldFlag) >= model.getVersion(flag)) {
                return false;
            }
            Map<String, F> before = flags;
            Map<String, F> updated = new HashMap<>(before);
            updated.put(key, flag);
            flags = Collections.unmodifiableMap(updated);
            storeAndTouch(context, flags);
            update = new Update<>(false, before, flags,
                    Collections.singletonList(key));
        }
        updateListener.onUpdate(update);
        return true;
    }

    /**
     * Applies an FDv2 change set: a full one replaces every flag, a partial one writes its flags without
     * comparing versions (the selector orders them), and either replaces the selector. A "none" change set
     * changes nothing. The flags are stored if the change set allows it.
     */
    public void apply(LDContext context, ChangeSet<Map<String, F>> changeSet) {
        // A change set without a selector has an empty one, and one without data has no flags.
        Selector selector = changeSet.getSelector() == null ? Selector.EMPTY : changeSet.getSelector();
        Map<String, F> data = changeSet.getData() == null ? Collections.<String, F>emptyMap()
                : changeSet.getData();
        switch (changeSet.getType()) {
            case Full:
                applyFullData(context, selector, data, changeSet.shouldPersist());
                break;
            case Partial:
                applyPartialData(context, selector, data, changeSet.shouldPersist());
                break;
            case None:
            default:
                break;
        }
    }

    /** @return the current selector; {@link Selector#EMPTY} after a context switch */
    public Selector getSelector() {
        synchronized (lock) {
            return currentSelector;
        }
    }

    /**
     * Replaces every flag, without storing them or changing the selector, as for bootstrap data, which data
     * from LaunchDarkly then replaces.
     *
     * @return false if the context is not current
     */
    public boolean replaceWithoutStoring(LDContext context, Map<String, F> newFlags) {
        return applyFullData(context, Selector.EMPTY, newFlags, false);
    }

    /**
     * Replaces every flag before any context is current, as for bootstrap data the application can
     * evaluate before identifying. Nothing is stored, and the selector is cleared.
     */
    public void preload(Map<String, F> newFlags) {
        Map<String, F> newData = Collections.unmodifiableMap(newFlags);
        Map<String, F> oldData;
        synchronized (lock) {
            currentSelector = Selector.EMPTY;
            oldData = flags;
            flags = newData;
            hasData = true;
        }
        updateListener.onUpdate(new Update<>(true, oldData, newData, changedKeys(oldData, newData)));
    }

    private boolean applyFullData(LDContext context, Selector selector, Map<String, F> items,
                                  boolean shouldPersist) {
        Map<String, F> newData = Collections.unmodifiableMap(items);
        Map<String, F> oldData;
        synchronized (lock) {
            if (!context.equals(currentContext)) {
                return false;
            }
            currentSelector = selector;
            oldData = flags;
            flags = newData;
            hasData = true;
            if (shouldPersist) {
                String contextId = ClientStorage.contextId(context);
                List<String> removedContextIds = new ArrayList<>();
                ContextIndex newIndex = index.updateTimestamp(contextId, System.currentTimeMillis())
                        .prune(maxCachedContexts, removedContextIds);
                index = newIndex;
                for (String removedContextId : removedContextIds) {
                    environmentStore.removeContextData(removedContextId);
                    logger.debug("Removed flag data for context {} from persistent store", removedContextId);
                }
                environmentStore.setContextData(contextId, ClientStorage.contextFingerprint(context),
                        model.serialize(newData));
                environmentStore.setIndex(newIndex);
                if (logger.isEnabled(LDLogLevel.DEBUG)) {
                    logger.debug("Stored context index is now: {}", newIndex.toJson());
                }
                logger.debug("Updated flag data for context {} in persistent store", contextId);
            }
        }
        updateListener.onUpdate(new Update<>(true, oldData, newData, changedKeys(oldData, newData)));
        return true;
    }

    /**
     * A flag counts as changed if it is new, gone, or has a different value: after a context switch the
     * same version can evaluate differently.
     */
    private Set<String> changedKeys(Map<String, F> oldData, Map<String, F> newData) {
        Set<String> updatedFlagKeys = new HashSet<>();
        for (Map.Entry<String, F> e : newData.entrySet()) {
            F oldFlag = oldData.get(e.getKey());
            if (oldFlag == null || !model.getValue(oldFlag).equals(model.getValue(e.getValue()))) {
                updatedFlagKeys.add(e.getKey());
            }
        }
        for (String oldKey : oldData.keySet()) {
            if (newData.get(oldKey) == null) {
                updatedFlagKeys.add(oldKey);
            }
        }
        return updatedFlagKeys;
    }

    private void applyPartialData(LDContext context, Selector selector, Map<String, F> items,
                                  boolean shouldPersist) {
        Update<F> update;
        synchronized (lock) {
            if (!context.equals(currentContext)) {
                return;
            }
            currentSelector = selector;
            Map<String, F> before = flags;
            Map<String, F> merged = new HashMap<>(before);
            Set<String> updatedFlagKeys = new HashSet<>();
            for (Map.Entry<String, F> entry : items.entrySet()) {
                merged.put(entry.getKey(), entry.getValue());
                updatedFlagKeys.add(entry.getKey());
            }
            flags = Collections.unmodifiableMap(merged);
            if (shouldPersist) {
                storeAndTouch(context, flags);
            }
            update = new Update<>(false, before, flags, updatedFlagKeys);
        }
        updateListener.onUpdate(update);
    }

    /** Stores a context's flags and moves it to the front of the index, without evicting. */
    private void storeAndTouch(LDContext context, Map<String, F> data) {
        String contextId = ClientStorage.contextId(context);
        environmentStore.setContextData(contextId, ClientStorage.contextFingerprint(context),
                model.serialize(data));
        index = index.updateTimestamp(contextId, System.currentTimeMillis());
        environmentStore.setIndex(index);
    }

    /**
     * The store as one context's data sources see it. A context switch invalidates it for good: then
     * writes do nothing and {@link #getSelector()} returns {@link Selector#EMPTY}.
     */
    public final class View implements SelectorSource {
        private boolean valid = true;

        private View() {}

        /** Invalidates the view for good, as a context switch does. */
        public void invalidate() {
            synchronized (lock) {
                valid = false;
            }
        }

        /** @see FlagStore#init */
        public void init(LDContext context, Map<String, F> items) {
            synchronized (lock) {
                if (!valid) {
                    return;
                }
                FlagStore.this.init(context, items);
            }
        }

        /** @see FlagStore#upsert */
        public boolean upsert(LDContext context, String key, F flag) {
            synchronized (lock) {
                if (!valid) {
                    return false;
                }
                return FlagStore.this.upsert(context, key, flag);
            }
        }

        /** @see FlagStore#apply */
        public void apply(LDContext context, ChangeSet<Map<String, F>> changeSet) {
            synchronized (lock) {
                if (!valid) {
                    return;
                }
                FlagStore.this.apply(context, changeSet);
            }
        }

        @Override
        public Selector getSelector() {
            synchronized (lock) {
                if (!valid) {
                    return Selector.EMPTY;
                }
                return FlagStore.this.getSelector();
            }
        }
    }
}
