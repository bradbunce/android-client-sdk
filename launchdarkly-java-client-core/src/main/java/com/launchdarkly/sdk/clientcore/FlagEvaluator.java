package com.launchdarkly.sdk.clientcore;

import com.launchdarkly.logging.LDLogLevel;
import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.EvaluationDetail;
import com.launchdarkly.sdk.EvaluationReason;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.LDValue;
import com.launchdarkly.sdk.LDValueType;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Evaluates a flag the way both client-side SDKs do, generic over the SDK's flag type. LaunchDarkly has already
 * evaluated each flag for the context, so evaluating one here means returning its result, checking its type, and
 * recording its analytics events:
 * <ul>
 * <li>A flag the SDK has no data for returns the default value with {@code FLAG_NOT_FOUND}, or with
 * {@code CLIENT_NOT_READY} while the SDK has no flag data at all (FLGEDETAIL 1.1).</li>
 * <li>Each prerequisite records an evaluation event before the flag's own (CSPE 1.2). Only the flags on the current
 * chain count as visited, so a cycle stops and a prerequisite shared by two branches is reported for both
 * (CSPE 1.2.5.2).</li>
 * <li>A flag with a null value, which LaunchDarkly sends when it could not evaluate it, returns the default value
 * with LaunchDarkly's reason and no variation (FLGEDETAIL 1.1.2, 1.1.3).</li>
 * <li>A typed variation method returns the default value with {@code WRONG_TYPE} for a flag of another type, even
 * when its default value is null.</li>
 * <li>The flag's event carries the reason when a {@code *VariationDetail} method was called or the flag tracks
 * reasons; an unknown flag's event carries it when a {@code *VariationDetail} method was called.</li>
 * <li>An unknown flag is logged at info level the first time for up to {@value #MAX_UNKNOWN_FLAGS_REPORTED} flag
 * keys, and at debug level otherwise, so a loop over a missing flag doesn't flood the log.</li>
 * </ul>
 * Internal: not part of either SDK's public API.
 *
 * @param <F> the SDK's flag type
 */
public final class FlagEvaluator<F> {
    /** Reads the fields of the SDK's flag type that an evaluation uses. */
    public interface FlagData<F> {
        /** @return the flag's value, never null; {@code LDValue.ofNull()} when LaunchDarkly could not evaluate it */
        LDValue getValue(F flag);

        /** @return the flag's variation index, or null */
        Integer getVariation(F flag);

        /** @return the flag's evaluation reason, or null */
        EvaluationReason getReason(F flag);

        /** @return the keys of the flag's prerequisites, or null if it has none */
        Iterable<String> getPrerequisites(F flag);

        /** @return the version events report for the flag */
        int getEventVersion(F flag);

        /** @return whether the flag records full feature events */
        boolean isTrackEvents(F flag);

        /** @return whether the flag's events always carry the reason */
        boolean isTrackReason(F flag);

        /** @return the time until which debug events are recorded, or null */
        Long getDebugEventsUntilDate(F flag);

        /** @return the flag's event sampling ratio; 1 for an SDK whose flags have none */
        long getSamplingRatio(F flag);

        /** @return whether the flag's evaluations are left out of summary events */
        boolean isExcludeFromSummaries(F flag);
    }

    /** The flags an evaluation reads its prerequisites from. */
    public interface Flags<F> {
        /**
         * @param key a flag key
         * @return the flag, or null if it is unknown or deleted
         */
        F get(String key);

        /** @return true if the SDK has flag data for the current context, from LaunchDarkly, a cache or bootstrap */
        boolean hasData();
    }

    /** Records the evaluation events, through the SDK's own event processor. */
    public interface Events {
        /**
         * Records one evaluation.
         *
         * @param context the context evaluated
         * @param flagKey the flag
         * @param flagVersion the version events report, or -1 for an unknown flag
         * @param variation the variation of the result, or {@link EvaluationDetail#NO_VARIATION}
         * @param value the value returned
         * @param reason the reason, or null to leave it off the event
         * @param defaultValue the caller's default value
         * @param trackEvents whether the flag records full feature events
         * @param debugEventsUntilDate the time until which debug events are recorded, or null
         * @param samplingRatio the event sampling ratio
         * @param excludeFromSummaries whether the evaluation is left out of summary events
         */
        void recordEvaluation(LDContext context, String flagKey, int flagVersion, int variation, LDValue value,
                              EvaluationReason reason, LDValue defaultValue, boolean trackEvents,
                              Long debugEventsUntilDate, long samplingRatio, boolean excludeFromSummaries);
    }

    /** What an evaluation of a flag read returns, as a deduping hook's exposure key describes it. */
    public static final class Exposure {
        /** The value returned: the flag's, or the default value when the evaluation falls back to it. */
        public final LDValue value;
        /** The variation returned, or {@link EvaluationDetail#NO_VARIATION}. */
        public final int variation;
        /** The version events report, or -1 for an unknown flag. */
        public final int flagVersion;

        private Exposure(LDValue value, int variation, int flagVersion) {
            this.value = value;
            this.variation = variation;
            this.flagVersion = flagVersion;
        }
    }

    /** How many unknown flag keys are logged at info level before the rest go to debug. */
    public static final int MAX_UNKNOWN_FLAGS_REPORTED = 100;

    /** The version an unknown flag's events report. */
    public static final int NO_VERSION = -1;

    private final FlagData<F> data;
    private final Events events;
    private final LDLogger logger;
    private final Set<String> unknownFlagsReported =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    /**
     * @param data reads the SDK's flags
     * @param events records evaluation events
     * @param logger where evaluation warnings go
     */
    public FlagEvaluator(FlagData<F> data, Events events, LDLogger logger) {
        this.data = data;
        this.events = events;
        this.logger = logger;
    }

    /**
     * Evaluates a flag the caller has already read, so the result is the one a hook was told about.
     *
     * @param flags where prerequisites are read from, and whether the SDK has data yet
     * @param context the context, read once by the caller for the flag, its prerequisites and its hooks
     * @param flagKey the flag
     * @param flag the caller's read of the flag, or null if it is unknown or deleted
     * @param defaultValue the caller's default value, normalized
     * @param requiredType the type the variation method returns, or null for any JSON type
     * @param detailRequested true for a {@code *VariationDetail} method
     * @return the result
     */
    public EvaluationDetail<LDValue> evaluate(Flags<F> flags, LDContext context, String flagKey, F flag,
                                              LDValue defaultValue, LDValueType requiredType,
                                              boolean detailRequested) {
        return evaluate(flags, context, flagKey, flag, defaultValue, requiredType, detailRequested, null);
    }

    /**
     * Describes what {@link #evaluate} returns for the same read of a flag, without evaluating it: a deduping hook
     * decides before the evaluation runs.
     *
     * @param flag the read of the flag, or null if it is unknown or deleted
     * @param defaultValue the caller's default value, normalized
     * @param requiredType the type the variation method returns, or null for any JSON type
     * @return the value, variation and version the evaluation returns and reports
     */
    public Exposure exposure(F flag, LDValue defaultValue, LDValueType requiredType) {
        if (flag == null) {
            return new Exposure(defaultValue, EvaluationDetail.NO_VARIATION, NO_VERSION);
        }
        LDValue value = data.getValue(flag);
        boolean returnsDefault = value.isNull() || (requiredType != null && value.getType() != requiredType);
        Integer variation = data.getVariation(flag);
        return new Exposure(returnsDefault ? defaultValue : value,
                returnsDefault || variation == null ? EvaluationDetail.NO_VARIATION : variation,
                data.getEventVersion(flag));
    }

    private EvaluationDetail<LDValue> evaluate(Flags<F> flags, LDContext context, String flagKey, F flag,
                                               LDValue defaultValue, LDValueType requiredType,
                                               boolean detailRequested, Set<String> path) {
        EvaluationDetail<LDValue> result;
        if (flag == null) {
            result = unknownFlag(flags, flagKey, defaultValue);
            events.recordEvaluation(context, flagKey, NO_VERSION, EvaluationDetail.NO_VARIATION, defaultValue,
                    detailRequested ? result.getReason() : null, defaultValue, false, null, 1, false);
        } else {
            Iterable<String> prerequisites = data.getPrerequisites(flag);
            if (prerequisites != null) {
                // Allocated on the first flag that has prerequisites, so a flag without any (the common case)
                // pays for nothing. It holds only the current chain: add on the way down, remove on the way up.
                if (path == null) {
                    path = new HashSet<>();
                }
                path.add(flagKey);
                try {
                    for (String prerequisite : prerequisites) {
                        if (!path.contains(prerequisite)) {
                            evaluate(flags, context, prerequisite, flags.get(prerequisite), LDValue.ofNull(), null,
                                    false, path);
                        }
                    }
                } finally {
                    path.remove(flagKey);
                }
            }

            LDValue value = data.getValue(flag);
            if (value.isNull()) {
                logger.warn("Feature flag \"{}\" retrieved with no value; returning default value", flagKey);
                result = EvaluationDetail.fromValue(defaultValue, EvaluationDetail.NO_VARIATION, data.getReason(flag));
            } else if (requiredType != null && value.getType() != requiredType) {
                logger.warn("Feature flag \"{}\" with type {} retrieved as {}; returning default value", flagKey,
                        value.getType(), requiredType);
                result = EvaluationDetail.error(EvaluationReason.ErrorKind.WRONG_TYPE, defaultValue);
            } else {
                Integer variation = data.getVariation(flag);
                result = EvaluationDetail.fromValue(value,
                        variation == null ? EvaluationDetail.NO_VARIATION : variation, data.getReason(flag));
            }
            boolean includeReason = detailRequested || data.isTrackReason(flag);
            events.recordEvaluation(context, flagKey, data.getEventVersion(flag), result.getVariationIndex(),
                    result.getValue(), includeReason ? result.getReason() : null, defaultValue,
                    data.isTrackEvents(flag), data.getDebugEventsUntilDate(flag), data.getSamplingRatio(flag),
                    data.isExcludeFromSummaries(flag));
        }

        // Checked first: three arguments go through the varargs overload, which builds its array whether or not
        // debug logging is on.
        if (logger.isEnabled(LDLogLevel.DEBUG)) {
            logger.debug("returning variation: {} flagKey: {} context key: {}", result, flagKey, context.getKey());
        }
        return result;
    }

    private EvaluationDetail<LDValue> unknownFlag(Flags<F> flags, String flagKey, LDValue defaultValue) {
        if (!flags.hasData()) {
            logger.debug("No flag values yet; returning default value for \"{}\"", flagKey);
            return EvaluationDetail.error(EvaluationReason.ErrorKind.CLIENT_NOT_READY, defaultValue);
        }
        // A Java caller can pass a null key, and the set, backed by a ConcurrentHashMap, throws on one.
        if (flagKey != null && unknownFlagsReported.size() < MAX_UNKNOWN_FLAGS_REPORTED
                && unknownFlagsReported.add(flagKey)) {
            logger.info("Unknown feature flag \"{}\"; returning default value", flagKey);
        } else {
            logger.debug("Unknown feature flag \"{}\"; returning default value", flagKey);
        }
        return EvaluationDetail.error(EvaluationReason.ErrorKind.FLAG_NOT_FOUND, defaultValue);
    }
}
