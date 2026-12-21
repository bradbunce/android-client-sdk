package com.launchdarkly.sdk.clientcore;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import com.launchdarkly.sdk.ContextKind;
import com.launchdarkly.sdk.EvaluationReason;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.LDValue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;

public class TestFlagsTest {
    private static final LDContext USER = LDContext.create("user-key");
    private static final LDContext ORG = LDContext.create(ContextKind.of("org"), "org-key");

    private final TestFlags flags = new TestFlags();

    @Test
    public void aNewFlagIsABooleanFlagThatServesTrueAtVersionOne() {
        flags.update(flags.rulesFor("f"));

        TestFlags.Result r = flags.evaluate("f", USER);
        assertEquals(LDValue.of(true), r.getValue());
        assertEquals(Integer.valueOf(0), r.getVariation());
        assertEquals(1, r.getVersion());
        assertEquals(EvaluationReason.fallthrough(), r.getReason());
    }

    @Test
    public void anUnknownFlagHasNoResult() {
        assertNull(flags.evaluate("missing", USER));
    }

    @Test
    public void eachUpdateRaisesTheVersionAndRulesForStartsFromTheLastUpdate() {
        TestFlags.Rules rules = flags.rulesFor("f");
        rules.setDefaultVariation(TestFlags.FALSE_VARIATION);
        assertEquals(1, flags.update(rules));

        TestFlags.Rules again = flags.rulesFor("f");
        assertEquals(LDValue.of(false), flags.evaluate("f", USER).getValue());
        assertEquals(2, flags.update(again));
        assertEquals(LDValue.of(false), flags.evaluate("f", USER).getValue());
    }

    @Test
    public void changesAfterAnUpdateHaveNoEffectUntilTheNextUpdate() {
        TestFlags.Rules rules = flags.rulesFor("f");
        flags.update(rules);
        rules.setDefaultVariation(TestFlags.FALSE_VARIATION);
        flags.rulesFor("f").setDefaultVariation(TestFlags.FALSE_VARIATION);

        assertEquals(LDValue.of(true), flags.evaluate("f", USER).getValue());
    }

    @Test
    public void evaluateAllListsFlagsInTheOrderTheyWereFirstAdded() {
        for (String key : new String[] { "c", "a", "b" }) {
            flags.update(flags.rulesFor(key));
        }
        flags.update(flags.rulesFor("a"));

        assertEquals(Arrays.asList("c", "a", "b"), new ArrayList<>(flags.evaluateAll(USER).keySet()));
    }

    @Test
    public void aTargetedContextGetsItsVariationWithTargetMatch() {
        TestFlags.Rules rules = flags.rulesFor("f");
        rules.target(null, "user-key", TestFlags.FALSE_VARIATION);
        rules.setIndexFunction(c -> TestFlags.TRUE_VARIATION);
        flags.update(rules);

        TestFlags.Result r = flags.evaluate("f", USER);
        assertEquals(LDValue.of(false), r.getValue());
        assertEquals(EvaluationReason.targetMatch(), r.getReason());
        assertEquals(LDValue.of(true), flags.evaluate("f", LDContext.create("someone-else")).getValue());
    }

    @Test
    public void aMultiKindContextIsTargetedByAnyOfItsContexts() {
        TestFlags.Rules rules = flags.rulesFor("f");
        rules.target(ContextKind.of("org"), "org-key", TestFlags.FALSE_VARIATION);
        flags.update(rules);

        TestFlags.Result r = flags.evaluate("f", LDContext.createMulti(USER, ORG));
        assertEquals(LDValue.of(false), r.getValue());
        assertEquals(EvaluationReason.targetMatch(), r.getReason());
    }

    @Test
    public void aFunctionsResultIsReportedAsFallthrough() {
        TestFlags.Rules rules = flags.rulesFor("f");
        rules.setIndexFunction(c -> TestFlags.FALSE_VARIATION);
        flags.update(rules);

        TestFlags.Result r = flags.evaluate("f", USER);
        assertEquals(LDValue.of(false), r.getValue());
        assertEquals(EvaluationReason.fallthrough(), r.getReason());
    }

    @Test
    public void aFunctionReturningNullMeansTheDefaultVariation() {
        TestFlags.Rules rules = flags.rulesFor("f");
        rules.setDefaultVariation(TestFlags.FALSE_VARIATION);
        rules.setIndexFunction(c -> null);
        flags.update(rules);

        assertEquals(LDValue.of(false), flags.evaluate("f", USER).getValue());
    }

    @Test
    public void anIndexOutsideTheVariationsGivesNullAndNoVariation() {
        TestFlags.Rules rules = flags.rulesFor("f");
        rules.setDefaultVariation(5);
        flags.update(rules);

        TestFlags.Result r = flags.evaluate("f", USER);
        assertEquals(LDValue.ofNull(), r.getValue());
        assertNull(r.getVariation());
    }

    @Test
    public void aValueFunctionUsesTheVariationsOfTheRulesItIsIn() {
        TestFlags.Rules rules = flags.rulesFor("f");
        rules.setVariations(LDValue.of("a"), LDValue.of("b"));
        rules.setValueFunction(c -> LDValue.of("b"));
        flags.update(rules);
        assertEquals(Integer.valueOf(1), flags.evaluate("f", USER).getVariation());

        TestFlags.Rules copy = flags.rulesFor("f");
        copy.setVariations(LDValue.of("b"), LDValue.of("c"));
        flags.update(copy);
        assertEquals(Integer.valueOf(0), flags.evaluate("f", USER).getVariation());
    }

    @Test
    public void aValueFunctionReturningAnUnknownValueMeansTheDefaultVariation() {
        TestFlags.Rules rules = flags.rulesFor("f");
        rules.setVariations(LDValue.of("a"), LDValue.of("b"));
        rules.setDefaultVariation(1);
        rules.setValueFunction(c -> LDValue.of("z"));
        flags.update(rules);

        assertEquals(LDValue.of("b"), flags.evaluate("f", USER).getValue());
    }

    @Test
    public void setDefaultValueAddsTheValueOnceAndRemovesTheFunction() {
        TestFlags.Rules rules = flags.rulesFor("f");
        rules.setIndexFunction(c -> TestFlags.FALSE_VARIATION);
        rules.setDefaultValue(LDValue.of("new"));
        assertEquals(2, rules.indexOrAdd(LDValue.of("new")));
        flags.update(rules);

        TestFlags.Result r = flags.evaluate("f", USER);
        assertEquals(LDValue.of("new"), r.getValue());
        assertEquals(Integer.valueOf(2), r.getVariation());
    }

    @Test
    public void aJavaNullIsTheSameValueAsJsonNull() {
        TestFlags.Rules rules = flags.rulesFor("f");
        rules.setVariations(LDValue.ofNull());
        assertEquals(0, rules.indexOrAdd(null));
    }
}
