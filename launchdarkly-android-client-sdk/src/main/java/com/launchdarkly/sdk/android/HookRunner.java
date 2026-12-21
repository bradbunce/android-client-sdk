package com.launchdarkly.sdk.android;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.EvaluationDetail;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.LDValue;
import com.launchdarkly.sdk.android.integrations.EvaluationExposureKeySupplier;
import com.launchdarkly.sdk.android.integrations.EvaluationSeriesContext;
import com.launchdarkly.sdk.android.integrations.Hook;
import com.launchdarkly.sdk.android.integrations.IdentifySeriesContext;
import com.launchdarkly.sdk.android.integrations.IdentifySeriesResult;
import com.launchdarkly.sdk.android.integrations.TrackSeriesContext;
import com.launchdarkly.sdk.clientcore.HookStages;

import java.util.Collection;
import java.util.Collections;
import java.util.List;

/**
 * Runs the SDK's hooks around evaluations, identifies and track calls. How the stages run, in what order, with
 * what series data, and how a failing hook is logged, is java-client-core's {@link HookStages}; this builds the
 * series contexts and calls the hooks.
 */
public class HookRunner {
    @FunctionalInterface
    public interface EvaluationMethod {
        EvaluationDetail<LDValue> evaluate();
    }

    @FunctionalInterface
    public interface AfterIdentifyMethod {
        void invoke(IdentifySeriesResult result);
    }

    // Metadata that is null or throws is logged, and the hook is named "unknown hook".
    private static final HookStages.NameReader<Hook> NAMES = hook -> hook.getMetadata().getName();

    private final HookStages<Hook> stages;

    // Handed to every evaluation series context, which calls it only if a hook asks what the
    // evaluation's result identifies. Dedupe is the only thing that asks, and only a hook that has
    // been wrapped in a DedupingHook dedupes, so an application without one never pays for this.
    private final EvaluationExposureKeySupplier exposureKeySupplier;

    /**
     * Builds a runner whose evaluations describe no result, so a hook that asks what one identifies
     * is told nothing and treats every evaluation as its own.
     */
    public HookRunner(LDLogger logger, List<Hook> initialHooks) {
        this(logger, initialHooks, null);
    }

    public HookRunner(LDLogger logger, List<Hook> initialHooks,
                      EvaluationExposureKeySupplier exposureKeySupplier) {
        this.stages = new HookStages<>(logger, NAMES, initialHooks);
        this.exposureKeySupplier = exposureKeySupplier;
    }

    /**
     * Adds a hook, which the next series to begin will run. A series already under way runs the hooks it began with.
     *
     * @param hook the hook to add
     */
    public void addHook(Hook hook) {
        addHooks(Collections.singletonList(hook));
    }

    /**
     * Adds hooks, which the next series to begin will run. A series already under way runs the hooks it began with.
     * <p>
     * The hooks become visible in a single step, so a series beginning on another thread runs either all of them or
     * none of them, never part of the group. Adding the hooks a plugin contributes this way, rather than with repeated
     * {@link #addHook(Hook)} calls, keeps hooks that are meant to work as a set from running half applied.
     *
     * @param hooksToAdd the hooks to add
     */
    public void addHooks(Collection<Hook> hooksToAdd) {
        stages.addHooks(hooksToAdd);
    }

    /**
     * Runs the evaluation series around an evaluation of a flag the caller has not read, so a hook
     * that asks what the evaluation's result identifies is told nothing.
     */
    public EvaluationDetail<LDValue> withEvaluation(String method, String key, LDContext context, LDValue defaultValue, EvaluationMethod evalMethod) {
        return withEvaluation(method, key, context, defaultValue, null, evalMethod);
    }

    /**
     * Runs the evaluation series around an evaluation, against the caller's own read of the flag.
     *
     * @param flag the read the evaluation derives its result from, so that a hook is told about the
     *             result the evaluation returns rather than about a later read of the store
     */
    public EvaluationDetail<LDValue> withEvaluation(String method, String key, LDContext context, LDValue defaultValue, DataModel.Flag flag, EvaluationMethod evalMethod) {
        return withEvaluation(method, key, context, defaultValue, flag, exposureKeySupplier, evalMethod);
    }

    /**
     * Runs the evaluation series around an evaluation, against the caller's own read of the flag, with
     * the supplier that describes this evaluation's result to a hook that asks.
     *
     * @param exposureKeySupplier builds the key identifying the result, for an evaluation whose variation
     *                            method requires a type the runner's own supplier does not know of
     */
    public EvaluationDetail<LDValue> withEvaluation(String method, String key, LDContext context, LDValue defaultValue,
                                                    DataModel.Flag flag,
                                                    EvaluationExposureKeySupplier exposureKeySupplier,
                                                    EvaluationMethod evalMethod) {
        if (stages.snapshot().isEmpty()) {
            return evalMethod.evaluate();
        }

        EvaluationSeriesContext seriesContext =
                new EvaluationSeriesContext(method, key, context, defaultValue, exposureKeySupplier, flag);
        HookStages<Hook>.Series series = stages.begin(HookStages.evaluationOf(key), "beforeEvaluation",
                (hook, data) -> hook.beforeEvaluation(seriesContext, data));
        EvaluationDetail<LDValue> result = evalMethod.evaluate();
        series.end("afterEvaluation", (hook, data) -> hook.afterEvaluation(seriesContext, data, result));
        return result;
    }

    public AfterIdentifyMethod identify(LDContext context, Integer timeout) {
        // The returned method runs when the identify completes, which is a round trip later, and ends the series
        // with the hooks it began with: a hook added in between is never given an "after" stage for a series whose
        // "before" stage it was never in.
        if (stages.snapshot().isEmpty()) {
            return (IdentifySeriesResult result) -> {};
        }

        IdentifySeriesContext seriesContext = new IdentifySeriesContext(context, timeout);
        HookStages<Hook>.Series series = stages.begin(HookStages.IDENTIFY, "beforeIdentify",
                (hook, data) -> hook.beforeIdentify(seriesContext, data));
        return (IdentifySeriesResult result) ->
                series.end("afterIdentify", (hook, data) -> hook.afterIdentify(seriesContext, data, result));
    }

    public void afterTrack(String key, LDContext context, LDValue data, Double metricValue) {
        if (stages.snapshot().isEmpty()) {
            return;
        }

        TrackSeriesContext seriesContext = new TrackSeriesContext(key, context, data, metricValue);
        // The track series has only an "after" stage, so hooks run in registration order, as required by
        // the shared SDK contract tests (unlike afterEvaluation/afterIdentify, which run in reverse).
        stages.runStage(HookStages.trackingOf(key), "afterTrack", hook -> hook.afterTrack(seriesContext));
    }
}
