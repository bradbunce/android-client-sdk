package com.launchdarkly.sdk.android;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.launchdarkly.sdk.android.subsystems.ClientContext;
import com.launchdarkly.sdk.android.subsystems.ComponentConfigurer;
import com.launchdarkly.sdk.android.subsystems.DataSource;
import com.launchdarkly.sdk.android.subsystems.DataSourceBuildInputs;
import com.launchdarkly.sdk.android.subsystems.DataSourceBuilder;
import com.launchdarkly.sdk.android.subsystems.DataSourceUpdateSink;
import com.launchdarkly.sdk.android.subsystems.DataSourceUpdateSinkV2;
import com.launchdarkly.sdk.android.subsystems.Initializer;
import com.launchdarkly.sdk.android.subsystems.InitializerFromCache;
import com.launchdarkly.sdk.android.subsystems.Synchronizer;
import com.launchdarkly.sdk.clientcore.PollTimes;

import java.io.Closeable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Builds an {@link FDv2DataSource} and resolves the mode table from
 * {@link DataSourceBuilder} factories into zero-arg {@link FDv2DataSource.DataSourceFactory}
 * instances. The resolved table is stored and exposed via {@link #getResolvedModeTable()}
 * so that {@link ConnectivityManager} can perform mode-to-definition lookups when switching modes.
 * <p>
 * Package-private — not part of the public SDK API.
 */
class FDv2DataSourceBuilder implements ComponentConfigurer<DataSource>, Closeable {

    private final Map<ConnectionMode, ModeDefinition> modeTable;
    private final ConnectionMode startingMode;
    private final ModeResolutionTable resolutionTable;

    // Read and reset by build; set by setActiveMode. buildForMode does both under the builder's lock, so that
    // one environment's build can't take the mode another environment set.
    private ConnectionMode activeMode;
    private boolean includeInitializers = true; // start with initializers
    /**
     * What each environment keeps across rebuilds. One builder builds the data sources of every environment
     * (secondary mobile keys), so nothing one environment uses may be shared with another: not its threads,
     * which its data source holds for as long as it runs, and not its poll times. Keyed by mobile key.
     */
    private final Map<String, Environment> environments = new HashMap<>();

    /** One environment's executor and poll times. */
    private static final class Environment {
        /** Created on the first build, and shut down when the environment or the builder closes. */
        ScheduledExecutorService executor;
        /**
         * The last poll for each context, kept across rebuilds so polling is rate limited (CONNMODE 3.1.1). In
         * memory only.
         */
        final PollTimes pollTimes = new PollTimes();
    }

    // The useReport warning logs once per builder; build runs again on every
    // connection mode switch.
    private boolean useReportWarningLogged;

    FDv2DataSourceBuilder() {
        this(DataSystemComponents.makeDefaultModeTable(), ConnectionMode.STREAMING, ModeResolutionTable.MOBILE);
    }

    FDv2DataSourceBuilder(
            @NonNull Map<ConnectionMode, ModeDefinition> modeTable,
            @NonNull ConnectionMode startingMode
    ) {
        this(modeTable, startingMode, ModeResolutionTable.MOBILE);
    }

    FDv2DataSourceBuilder(
            @NonNull Map<ConnectionMode, ModeDefinition> modeTable,
            @NonNull ConnectionMode startingMode,
            @NonNull ModeResolutionTable resolutionTable
    ) {
        this.modeTable = modeTable;
        this.startingMode = startingMode;
        this.resolutionTable = resolutionTable;
    }

    /**
     * Returns the mode resolution table used to map platform state to connection modes.
     *
     * @return the resolution table
     */
    @NonNull
    ModeResolutionTable getResolutionTable() {
        return resolutionTable;
    }

    @NonNull
    ConnectionMode getStartingMode() {
        return startingMode;
    }

    /**
     * Configures the mode to build for and whether to include initializers.
     * Called by {@link ConnectivityManager} before each {@link #build} call.
     *
     * @param mode               the target connection mode
     * @param includeInitializers true when the FDv2 selector is still empty (no fully-current
     *                           payload in the flag store); false once a non-empty selector exists
     */
    void setActiveMode(@NonNull ConnectionMode mode, boolean includeInitializers) {
        this.activeMode = mode;
        this.includeInitializers = includeInitializers;
    }

    /**
     * Builds the data source for a mode: {@link #setActiveMode} then {@link #build}, under one lock, since every
     * environment's {@link ConnectivityManager} calls this builder.
     */
    synchronized DataSource buildForMode(
            ClientContext clientContext, @NonNull ConnectionMode mode, boolean includeInitializers) {
        setActiveMode(mode, includeInitializers);
        return build(clientContext);
    }

    /**
     * Returns the raw {@link ModeDefinition} for the given mode, used by
     * {@link ConnectivityManager} for the CSFDV2 5.3.8 equivalence check.
     */
    ModeDefinition getModeDefinition(@NonNull ConnectionMode mode) {
        return modeTable.get(mode);
    }

    @Override
    public synchronized DataSource build(ClientContext clientContext) {
        if (clientContext.getHttp().isUseReport() && !useReportWarningLogged) {
            useReportWarningLogged = true;
            clientContext.getBaseLogger().warn(
                    "The useReport option has no effect when the data system is configured;"
                            + " requests use GET unless usePost is enabled.");
        }

        Environment environment = environmentFor(clientContext.getMobileKey());
        if (environment.executor == null) {
            // Pool size 4: supports the FDv2DataSource main loop (1), an active synchronizer
            // such as the streaming event loop (1), and the streaming reset threshold timer
            // (1 short-lived scheduled task). Only one mode is active at a time
            // (teardown/rebuild), so this pool serves all of one environment's components.
            environment.executor = Executors.newScheduledThreadPool(4);
        }
        ScheduledExecutorService executor = environment.executor;

        ConnectionMode mode = activeMode != null ? activeMode : startingMode;

        ModeDefinition modeDef = modeTable.get(mode);
        if (modeDef == null) {
            throw new IllegalStateException(
                    "Mode " + mode + " not found in mode table");
        }

        DataSourceBuildInputs inputs = makeInputs(clientContext, environment);
        ResolvedModeDefinition resolved = resolve(modeDef, inputs);

        DataSourceUpdateSink baseSink = clientContext.getDataSourceUpdateSink();
        if (!(baseSink instanceof DataSourceUpdateSinkV2)) {
            throw new IllegalStateException(
                    "FDv2DataSource requires a DataSourceUpdateSinkV2 implementation");
        }

        List<FDv2DataSource.DataSourceFactory<Initializer>> initFactories =
                includeInitializers ? resolved.getInitializerFactories() : Collections.<FDv2DataSource.DataSourceFactory<Initializer>>emptyList();

        // Reset includeInitializers to default after each build to prevent stale state.
        includeInitializers = true;

        return new FDv2DataSource(
                clientContext.getEvaluationContext(),
                initFactories,
                resolved.getSynchronizerFactories(),
                resolved.getFdv1FallbackSynchronizerFactory(),
                (DataSourceUpdateSinkV2) baseSink,
                executor,
                clientContext.getBaseLogger(),
                com.launchdarkly.sdk.clientcore.FDv2DataSource.DEFAULT_FALLBACK_TIMEOUT_MILLIS,
                com.launchdarkly.sdk.clientcore.FDv2DataSource.DEFAULT_RECOVERY_TIMEOUT_MILLIS,
                com.launchdarkly.sdk.clientcore.FDv2DataSource.DEFAULT_PARK_INITIAL_DELAY_MILLIS,
                com.launchdarkly.sdk.clientcore.FDv2DataSource.DEFAULT_PARK_MAX_DELAY_MILLIS,
                com.launchdarkly.sdk.clientcore.FDv2DataSource.DEFAULT_FAILOVER_DELAY_MILLIS,
                com.launchdarkly.sdk.clientcore.FDv2DataSource.DEFAULT_FDV1_FALLBACK_TTL_MILLIS,
                // The data the SDK holds decides whether a delta has a basis to apply to.
                ClientContextImpl.get(clientContext).getSelectorSource()
        );
    }

    /** Shuts down every environment's executor. A later build starts a new one. */
    @Override
    public synchronized void close() {
        for (Environment environment : environments.values()) {
            shutDown(environment);
        }
    }

    /**
     * Shuts down one environment's executor, when its {@link ConnectivityManager} closes, leaving the other
     * environments' running. A later build for it starts a new one; its poll times are kept.
     */
    synchronized void closeEnvironment(@Nullable String mobileKey) {
        Environment environment = environments.get(mobileKey == null ? "" : mobileKey);
        if (environment != null) {
            shutDown(environment);
        }
    }

    private static void shutDown(Environment environment) {
        if (environment.executor != null) {
            environment.executor.shutdownNow();
            environment.executor = null;
        }
    }

    private Environment environmentFor(@Nullable String mobileKey) {
        String key = mobileKey == null ? "" : mobileKey;
        Environment environment = environments.get(key);
        if (environment == null) {
            environment = new Environment();
            environments.put(key, environment);
        }
        return environment;
    }

    /** The executor an environment's data sources run on, or null if it has none running. For tests. */
    @Nullable
    synchronized ScheduledExecutorService executorFor(@Nullable String mobileKey) {
        Environment environment = environments.get(mobileKey == null ? "" : mobileKey);
        return environment == null ? null : environment.executor;
    }

    private DataSourceBuildInputsInternal makeInputs(ClientContext clientContext, Environment environment) {
        ClientContextImpl impl = ClientContextImpl.get(clientContext);
        SelectorSource selectorSource = impl.getSelectorSource();
        if (selectorSource == null) {
            selectorSource = () -> com.launchdarkly.sdk.fdv2.Selector.EMPTY;
        }
        return new DataSourceBuildInputsInternal(
                clientContext.getEvaluationContext(),
                clientContext.getServiceEndpoints(),
                clientContext.getHttp(),
                clientContext.isEvaluationReasons(),
                selectorSource,
                environment.executor,
                impl.getPlatformState().getCacheDir(),
                clientContext.getBaseLogger(),
                impl.getPerEnvironmentDataIfAvailable(),
                environment.pollTimes
        );
    }

    /** An environment's poll times. For tests. */
    synchronized PollTimes pollTimesFor(@Nullable String mobileKey) {
        return environmentFor(mobileKey).pollTimes;
    }

    private static ResolvedModeDefinition resolve(
            ModeDefinition def, DataSourceBuildInputs inputs
    ) {
        // Adapt each public DataSourceBuilder<Initializer> into the internal
        // FDv2DataSource.DataSourceFactory<Initializer> by capturing the inputs in a zero-arg
        // factory lambda. The InitializerFromCache marker on a builder must propagate to the
        // resulting factory so FDv2DataSource can identify cache initializers and run them
        // synchronously before startup. A plain lambda cannot carry the marker interface, so
        // those builders are wrapped in CacheInitializerFactory, which implements both the
        // factory contract and InitializerFromCache.
        List<FDv2DataSource.DataSourceFactory<Initializer>> initFactories = new ArrayList<>();
        for (DataSourceBuilder<Initializer> builder : def.getInitializers()) {
            if (builder instanceof InitializerFromCache) {
                initFactories.add(new CacheInitializerFactory(() -> builder.build(inputs)));
            } else {
                initFactories.add(() -> builder.build(inputs));
            }
        }
        List<FDv2DataSource.DataSourceFactory<Synchronizer>> syncFactories = new ArrayList<>();
        for (DataSourceBuilder<Synchronizer> builder : def.getSynchronizers()) {
            syncFactories.add(() -> builder.build(inputs));
        }
        DataSourceBuilder<Synchronizer> fdv1FallbackSynchronizer = def.getFdv1FallbackSynchronizer();
        FDv2DataSource.DataSourceFactory<Synchronizer> fdv1Factory =
                fdv1FallbackSynchronizer != null ? () -> fdv1FallbackSynchronizer.build(inputs) : null;
        return new ResolvedModeDefinition(initFactories, syncFactories, fdv1Factory);
    }

    /**
     * Wraps a {@link FDv2DataSource.DataSourceFactory} to carry the {@link InitializerFromCache}
     * marker so that {@link FDv2DataSource} can identify cache initializer factories at runtime.
     */
    private static class CacheInitializerFactory
            implements FDv2DataSource.DataSourceFactory<Initializer>, InitializerFromCache {
        private final FDv2DataSource.DataSourceFactory<Initializer> delegate;

        CacheInitializerFactory(FDv2DataSource.DataSourceFactory<Initializer> delegate) {
            this.delegate = delegate;
        }

        @Override
        public Initializer build() {
            return delegate.build();
        }
    }
}
