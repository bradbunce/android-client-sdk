package com.launchdarkly.sdk.clientcore;

import com.launchdarkly.sdk.ContextKind;
import com.launchdarkly.sdk.EvaluationReason;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.LDValue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The flags behind each SDK's {@code TestData}: the rules of each flag, its version, and the value it gives a
 * context. Each SDK's public {@code TestData.FlagBuilder} edits a {@link Rules}; how flags reach the SDK's client
 * stays with the SDK. Thread-safe. Internal: not part of either SDK's public API.
 */
public final class TestFlags {
    /** The index of {@code true} in a boolean flag's variations. */
    public static final int TRUE_VARIATION = 0;
    /** The index of {@code false} in a boolean flag's variations. */
    public static final int FALSE_VARIATION = 1;

    private final Object lock = new Object();
    // Insertion order, so a client lists flags in the order the test added them.
    private final Map<String, Rules> flags = new LinkedHashMap<>();
    private final Map<String, Integer> versions = new HashMap<>();

    /**
     * Returns a copy of a flag's current rules, or, for a flag not yet added, a boolean flag that serves
     * {@code true}. Changes to the copy take effect only when it is passed to {@link #update(Rules)}.
     *
     * @param key the flag key
     * @return rules to edit
     */
    public Rules rulesFor(String key) {
        synchronized (lock) {
            Rules existing = flags.get(key);
            if (existing != null) {
                return new Rules(existing);
            }
        }
        Rules rules = new Rules(key);
        rules.booleanFlag();
        return rules;
    }

    /**
     * Adds or replaces a flag with a copy of the given rules, so later changes to them have no effect, and
     * raises its version by one; a new flag gets version 1.
     *
     * @param rules the flag's rules
     * @return the flag's new version
     */
    public int update(Rules rules) {
        Rules copy = new Rules(rules);
        synchronized (lock) {
            Integer old = versions.get(copy.key);
            int version = old == null ? 1 : old + 1;
            versions.put(copy.key, version);
            flags.put(copy.key, copy);
            return version;
        }
    }

    /**
     * @param key the flag key
     * @param context the evaluation context
     * @return the flag's result for the context, or null if there is no such flag
     */
    public Result evaluate(String key, LDContext context) {
        synchronized (lock) {
            Rules rules = flags.get(key);
            return rules == null ? null : rules.evaluate(versions.get(key), context);
        }
    }

    /**
     * @param context the evaluation context
     * @return every flag's result for the context, by key, in the order the flags were first added
     */
    public Map<String, Result> evaluateAll(LDContext context) {
        Map<String, Result> out = new LinkedHashMap<>();
        synchronized (lock) {
            for (Map.Entry<String, Rules> e : flags.entrySet()) {
                out.put(e.getKey(), e.getValue().evaluate(versions.get(e.getKey()), context));
            }
        }
        return out;
    }

    /**
     * @param value a boolean flag's value
     * @return the index of that value in a boolean flag's variations
     */
    public static int variationForBoolean(boolean value) {
        return value ? TRUE_VARIATION : FALSE_VARIATION;
    }

    /** Chooses a variation index for a context: null means the flag's default variation. */
    public interface IndexFunction {
        /**
         * @param context the evaluation context
         * @return the variation index, or null
         */
        Integer apply(LDContext context);
    }

    /** Chooses a value for a context: null, or a value that isn't one of the variations, means the default. */
    public interface ValueFunction {
        /**
         * @param context the evaluation context
         * @return the value, or null
         */
        LDValue apply(LDContext context);
    }

    /**
     * One flag's rules. A context gets, in order of precedence: the variation targeted at its key (for a
     * multi-kind context, the first of its contexts that is targeted), the result of the variation function, or
     * the default variation. Values are normalized, so a Java null is JSON null. Not thread-safe: each builder
     * has its own, and {@link TestFlags#update(Rules)} keeps a copy.
     */
    public static final class Rules {
        private final String key;
        private final List<LDValue> variations;
        private int defaultVariation;
        private final Map<ContextKind, Map<String, Integer>> targets;
        private IndexFunction indexFunction;
        private ValueFunction valueFunction;

        private Rules(String key) {
            this.key = key;
            this.variations = new ArrayList<>();
            this.targets = new HashMap<>();
        }

        /**
         * @param from the rules to copy
         */
        public Rules(Rules from) {
            this.key = from.key;
            this.variations = new ArrayList<>(from.variations);
            this.defaultVariation = from.defaultVariation;
            this.targets = new HashMap<>();
            for (Map.Entry<ContextKind, Map<String, Integer>> e : from.targets.entrySet()) {
                this.targets.put(e.getKey(), new HashMap<>(e.getValue()));
            }
            this.indexFunction = from.indexFunction;
            this.valueFunction = from.valueFunction;
        }

        /** @return the flag key */
        public String getKey() {
            return key;
        }

        /** Makes this a boolean flag with variations {@code true} and {@code false}, if it isn't already. */
        public void booleanFlag() {
            boolean isBoolean = variations.size() == 2
                    && variations.get(TRUE_VARIATION).equals(LDValue.of(true))
                    && variations.get(FALSE_VARIATION).equals(LDValue.of(false));
            if (!isBoolean) {
                setVariations(LDValue.of(true), LDValue.of(false));
            }
        }

        /**
         * Replaces the variations. Indexes already set are kept, so they may now name other values or none.
         *
         * @param values the variation values, in order
         */
        public void setVariations(LDValue... values) {
            variations.clear();
            for (LDValue v : values) {
                variations.add(LDValue.normalize(v));
            }
        }

        /**
         * @param variationIndex the variation every context gets by default
         */
        public void setDefaultVariation(int variationIndex) {
            defaultVariation = variationIndex;
        }

        /**
         * Sets the value every context gets by default, adding it to the variations if necessary, and removes
         * any variation function.
         *
         * @param value the value
         */
        public void setDefaultValue(LDValue value) {
            defaultVariation = indexOrAdd(value);
            indexFunction = null;
            valueFunction = null;
        }

        /**
         * @param contextKind the context kind, or null for {@code user}
         * @param contextKey the context key
         * @param variationIndex the variation that context gets
         */
        public void target(ContextKind contextKind, String contextKey, int variationIndex) {
            ContextKind kind = contextKind == null ? ContextKind.DEFAULT : contextKind;
            Map<String, Integer> forKind = targets.get(kind);
            if (forKind == null) {
                forKind = new HashMap<>();
                targets.put(kind, forKind);
            }
            forKind.put(contextKey, variationIndex);
        }

        /**
         * @param value a value
         * @return its index in the variations, after adding it if it wasn't there
         */
        public int indexOrAdd(LDValue value) {
            LDValue v = LDValue.normalize(value);
            int i = variations.indexOf(v);
            if (i >= 0) {
                return i;
            }
            variations.add(v);
            return variations.size() - 1;
        }

        /**
         * Chooses the variation with a function, replacing any earlier function.
         *
         * @param function the function, or null for none
         */
        public void setIndexFunction(IndexFunction function) {
            indexFunction = function;
            valueFunction = null;
        }

        /**
         * Chooses the variation with a function returning a value, replacing any earlier function. The value is
         * looked up in these rules' variations when the flag is evaluated, so a copy uses its own variations.
         *
         * @param function the function, or null for none
         */
        public void setValueFunction(ValueFunction function) {
            valueFunction = function;
            indexFunction = null;
        }

        private Integer targeted(LDContext context) {
            for (int i = 0; i < context.getIndividualContextCount(); i++) {
                LDContext c = context.getIndividualContext(i);
                Map<String, Integer> forKind = targets.get(c.getKind());
                Integer v = forKind == null ? null : forKind.get(c.getKey());
                if (v != null) {
                    return v;
                }
            }
            return null;
        }

        private Integer chosenByFunction(LDContext context) {
            if (indexFunction != null) {
                return indexFunction.apply(context);
            }
            if (valueFunction != null) {
                LDValue v = valueFunction.apply(context);
                int i = v == null ? -1 : variations.indexOf(LDValue.normalize(v));
                return i < 0 ? null : i;
            }
            return null;
        }

        // A function's result isn't a target, so it is reported as FALLTHROUGH, as LaunchDarkly reports a flag
        // with no targeting rules. An index outside the variations gives JSON null and no variation index.
        Result evaluate(int version, LDContext context) {
            Integer targeted = targeted(context);
            Integer chosen = targeted != null ? targeted : chosenByFunction(context);
            int variation = chosen == null ? defaultVariation : chosen;
            boolean inRange = variation >= 0 && variation < variations.size();
            EvaluationReason reason = targeted != null ? EvaluationReason.targetMatch()
                    : EvaluationReason.fallthrough();
            return new Result(inRange ? variations.get(variation) : LDValue.ofNull(),
                    inRange ? Integer.valueOf(variation) : null, version, reason);
        }
    }

    /** A flag's result for one context. */
    public static final class Result {
        private final LDValue value;
        private final Integer variation;
        private final int version;
        private final EvaluationReason reason;

        Result(LDValue value, Integer variation, int version, EvaluationReason reason) {
            this.value = value;
            this.variation = variation;
            this.version = version;
            this.reason = reason;
        }

        /** @return the value, never null */
        public LDValue getValue() {
            return value;
        }

        /** @return the variation index, or null if the index was outside the variations */
        public Integer getVariation() {
            return variation;
        }

        /** @return the flag's version */
        public int getVersion() {
            return version;
        }

        /** @return TARGET_MATCH for a targeted context, otherwise FALLTHROUGH */
        public EvaluationReason getReason() {
            return reason;
        }
    }
}
