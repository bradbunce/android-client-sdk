package com.launchdarkly.sdk.android;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.android.interfaces.ServiceEndpoints;
import com.launchdarkly.sdk.android.subsystems.DataSourceBuildInputs;
import com.launchdarkly.sdk.android.subsystems.HttpConfiguration;
import com.launchdarkly.sdk.clientcore.PollTimes;

import java.io.File;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Package-private subclass of {@link DataSourceBuildInputs} that carries additional
 * internal-only dependencies not exposed in the public API.
 * <p>
 * This follows the same pattern as {@link ClientContextImpl} extending
 * {@link com.launchdarkly.sdk.android.subsystems.ClientContext}: the public base class
 * defines the stable contract for customer-implemented components, while this subclass
 * adds SDK-internal properties that our built-in components can access via
 * {@link #get(DataSourceBuildInputs)}.
 * <p>
 * This class is for internal SDK use only. It is not subject to any backwards
 * compatibility guarantees.
 */
final class DataSourceBuildInputsInternal extends DataSourceBuildInputs {

    @Nullable
    private final PersistentDataStoreWrapper.ReadOnlyPerEnvironmentData perEnvironmentData;
    @Nullable
    private final PollTimes pollTimes;

    DataSourceBuildInputsInternal(
            LDContext evaluationContext,
            ServiceEndpoints serviceEndpoints,
            HttpConfiguration http,
            boolean evaluationReasons,
            SelectorSource selectorSource,
            ScheduledExecutorService sharedExecutor,
            @NonNull File cacheDir,
            LDLogger baseLogger,
            @Nullable PersistentDataStoreWrapper.ReadOnlyPerEnvironmentData perEnvironmentData
    ) {
        this(evaluationContext, serviceEndpoints, http, evaluationReasons, selectorSource, sharedExecutor, cacheDir,
                baseLogger, perEnvironmentData, null);
    }

    DataSourceBuildInputsInternal(
            LDContext evaluationContext,
            ServiceEndpoints serviceEndpoints,
            HttpConfiguration http,
            boolean evaluationReasons,
            SelectorSource selectorSource,
            ScheduledExecutorService sharedExecutor,
            @NonNull File cacheDir,
            LDLogger baseLogger,
            @Nullable PersistentDataStoreWrapper.ReadOnlyPerEnvironmentData perEnvironmentData,
            @Nullable PollTimes pollTimes
    ) {
        super(evaluationContext, serviceEndpoints, http, evaluationReasons,
                selectorSource, sharedExecutor, cacheDir, baseLogger);
        this.perEnvironmentData = perEnvironmentData;
        this.pollTimes = pollTimes;
    }

    /**
     * The poll time of the context being built for, for rate limiting polls across the SDK's polling sources
     * (CONNMODE 3.1.1).
     *
     * @return the poll time, or null if these inputs carry no poll times
     */
    @Nullable
    PollTimes.ForContext getPollTime() {
        return pollTimes == null ? null : pollTimes.forContext(getEvaluationContext());
    }

    /**
     * Unwraps a {@link DataSourceBuildInputs} to obtain the internal subclass.
     * If the instance is already a {@code DataSourceBuildInputsInternal}, it is
     * returned directly. Otherwise a wrapper is created with null internal fields.
     */
    static DataSourceBuildInputsInternal get(DataSourceBuildInputs inputs) {
        if (inputs instanceof DataSourceBuildInputsInternal) {
            return (DataSourceBuildInputsInternal) inputs;
        }
        return new DataSourceBuildInputsInternal(
                inputs.getEvaluationContext(),
                inputs.getServiceEndpoints(),
                inputs.getHttp(),
                inputs.isEvaluationReasons(),
                inputs.getSelectorSource(),
                inputs.getSharedExecutor(),
                inputs.getCacheDir(),
                inputs.getBaseLogger(),
                null
        );
    }

    @Nullable
    PersistentDataStoreWrapper.ReadOnlyPerEnvironmentData getPerEnvironmentDataIfAvailable() {
        return perEnvironmentData;
    }
}
