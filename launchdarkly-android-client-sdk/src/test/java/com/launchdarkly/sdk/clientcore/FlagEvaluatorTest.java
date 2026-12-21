package com.launchdarkly.sdk.clientcore;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import com.launchdarkly.logging.LDLogLevel;
import com.launchdarkly.logging.LogCapture;
import com.launchdarkly.sdk.EvaluationDetail;
import com.launchdarkly.sdk.EvaluationReason;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.LDValue;
import com.launchdarkly.sdk.LDValueType;
import com.launchdarkly.sdk.android.LogCaptureRule;

import org.junit.Rule;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Core's evaluator over a minimal flag type. Android's evaluation tests, which run on an emulator, cover it
 * through the client; these cover the behaviors the two SDKs settled on when it moved to core.
 */
public class FlagEvaluatorTest {
    private static final LDContext CONTEXT = LDContext.create("user-key");

    @Rule
    public LogCaptureRule logging = new LogCaptureRule();

    private static final class TestFlag {
        final LDValue value;
        final Integer variation;
        final EvaluationReason reason;
        final List<String> prerequisites;
        final boolean trackReason;

        TestFlag(LDValue value, Integer variation, String... prerequisites) {
            this(value, variation, false, prerequisites);
        }

        TestFlag(LDValue value, Integer variation, boolean trackReason, String... prerequisites) {
            this.value = value;
            this.variation = variation;
            this.reason = EvaluationReason.fallthrough();
            this.prerequisites = prerequisites.length == 0 ? null : Arrays.asList(prerequisites);
            this.trackReason = trackReason;
        }
    }

    private static final FlagEvaluator.FlagData<TestFlag> DATA = new FlagEvaluator.FlagData<TestFlag>() {
        @Override public LDValue getValue(TestFlag flag) { return flag.value; }
        @Override public Integer getVariation(TestFlag flag) { return flag.variation; }
        @Override public EvaluationReason getReason(TestFlag flag) { return flag.reason; }
        @Override public Iterable<String> getPrerequisites(TestFlag flag) { return flag.prerequisites; }
        @Override public int getEventVersion(TestFlag flag) { return 7; }
        @Override public boolean isTrackEvents(TestFlag flag) { return false; }
        @Override public boolean isTrackReason(TestFlag flag) { return flag.trackReason; }
        @Override public Long getDebugEventsUntilDate(TestFlag flag) { return null; }
        @Override public long getSamplingRatio(TestFlag flag) { return 1; }
        @Override public boolean isExcludeFromSummaries(TestFlag flag) { return false; }
    };

    /** One recorded evaluation event: the flag key, variation, value and reason. */
    private static final class Recorded {
        final String flagKey;
        final int variation;
        final LDValue value;
        final EvaluationReason reason;

        Recorded(String flagKey, int variation, LDValue value, EvaluationReason reason) {
            this.flagKey = flagKey;
            this.variation = variation;
            this.value = value;
            this.reason = reason;
        }
    }

    private final List<Recorded> events = new ArrayList<>();
    private final Map<String, TestFlag> flagMap = new HashMap<>();
    private boolean hasData = true;

    private final FlagEvaluator.Flags<TestFlag> flags = new FlagEvaluator.Flags<TestFlag>() {
        @Override public TestFlag get(String key) { return flagMap.get(key); }
        @Override public boolean hasData() { return hasData; }
    };

    private FlagEvaluator<TestFlag> evaluator() {
        return new FlagEvaluator<>(DATA,
                (context, flagKey, flagVersion, variation, value, reason, defaultValue, trackEvents,
                 debugEventsUntilDate, samplingRatio, excludeFromSummaries) ->
                        events.add(new Recorded(flagKey, variation, value, reason)),
                logging.logger);
    }

    private EvaluationDetail<LDValue> evaluate(FlagEvaluator<TestFlag> evaluator, String key, LDValue defaultValue,
                                               LDValueType requiredType, boolean detail) {
        return evaluator.evaluate(flags, CONTEXT, key, flagMap.get(key), defaultValue, requiredType, detail);
    }

    @Test
    public void anUnknownFlagIsClientNotReadyBeforeAnyDataAndFlagNotFoundAfter() {
        FlagEvaluator<TestFlag> evaluator = evaluator();
        hasData = false;
        EvaluationDetail<LDValue> before = evaluate(evaluator, "missing", LDValue.of(false), LDValueType.BOOLEAN, true);
        hasData = true;
        EvaluationDetail<LDValue> after = evaluate(evaluator, "missing", LDValue.of(false), LDValueType.BOOLEAN, true);

        assertEquals(EvaluationDetail.error(EvaluationReason.ErrorKind.CLIENT_NOT_READY, LDValue.of(false)), before);
        assertEquals(EvaluationDetail.error(EvaluationReason.ErrorKind.FLAG_NOT_FOUND, LDValue.of(false)), after);
    }

    @Test
    public void anUnknownFlagsEventCarriesTheReasonOnlyForADetailMethod() {
        FlagEvaluator<TestFlag> evaluator = evaluator();
        evaluate(evaluator, "missing", LDValue.of("x"), LDValueType.STRING, false);
        evaluate(evaluator, "missing", LDValue.of("x"), LDValueType.STRING, true);

        assertNull(events.get(0).reason);
        assertEquals(EvaluationReason.error(EvaluationReason.ErrorKind.FLAG_NOT_FOUND), events.get(1).reason);
    }

    @Test
    public void aFlagWithNoValueReturnsTheDefaultWithItsReasonAndNoVariation() {
        flagMap.put("off", new TestFlag(LDValue.ofNull(), 2));
        EvaluationDetail<LDValue> result = evaluate(evaluator(), "off", LDValue.of(3), LDValueType.NUMBER, true);

        assertEquals(EvaluationDetail.fromValue(LDValue.of(3), EvaluationDetail.NO_VARIATION,
                EvaluationReason.fallthrough()), result);
        assertEquals(EvaluationDetail.NO_VARIATION, events.get(0).variation);
    }

    @Test
    public void aTypedMethodChecksTheTypeEvenWithANullDefault() {
        flagMap.put("number", new TestFlag(LDValue.of(5), 0));
        EvaluationDetail<LDValue> result = evaluate(evaluator(), "number", LDValue.ofNull(), LDValueType.STRING, false);

        assertEquals(EvaluationDetail.error(EvaluationReason.ErrorKind.WRONG_TYPE, LDValue.ofNull()), result);
        assertEquals(LDValue.ofNull(), events.get(0).value);
        assertEquals(EvaluationDetail.NO_VARIATION, events.get(0).variation);
    }

    @Test
    public void prerequisitesAreReportedFirstAndACycleStops() {
        flagMap.put("top", new TestFlag(LDValue.of(true), 1, "a", "b"));
        flagMap.put("a", new TestFlag(LDValue.of(true), 0, "shared", "top"));
        flagMap.put("b", new TestFlag(LDValue.of(true), 0, "shared"));
        flagMap.put("shared", new TestFlag(LDValue.of(true), 0));
        evaluate(evaluator(), "top", LDValue.of(false), LDValueType.BOOLEAN, false);

        List<String> order = new ArrayList<>();
        for (Recorded e : events) {
            order.add(e.flagKey);
        }
        assertEquals(Arrays.asList("shared", "a", "shared", "b", "top"), order);
    }

    @Test
    public void aFlagThatTracksReasonsPutsTheReasonOnItsEvent() {
        flagMap.put("tracked", new TestFlag(LDValue.of(true), 1, true));
        evaluate(evaluator(), "tracked", LDValue.of(false), LDValueType.BOOLEAN, false);

        assertEquals(EvaluationReason.fallthrough(), events.get(0).reason);
    }

    @Test
    public void unknownFlagsAreLoggedAtInfoForTheFirstHundredKeysOnly() {
        FlagEvaluator<TestFlag> evaluator = evaluator();
        for (int i = 0; i <= FlagEvaluator.MAX_UNKNOWN_FLAGS_REPORTED; i++) {
            evaluate(evaluator, "missing-" + i, LDValue.of(false), LDValueType.BOOLEAN, false);
            evaluate(evaluator, "missing-" + i, LDValue.of(false), LDValueType.BOOLEAN, false);
        }

        int infos = 0;
        for (LogCapture.Message message : logging.logCapture.getMessages()) {
            if (message.getLevel() == LDLogLevel.INFO && message.getText().startsWith("Unknown feature flag")) {
                infos++;
            }
        }
        assertEquals(FlagEvaluator.MAX_UNKNOWN_FLAGS_REPORTED, infos);
    }

    @Test
    public void theExposureDescribesWhatTheEvaluationReturns() {
        FlagEvaluator<TestFlag> evaluator = evaluator();
        TestFlag text = new TestFlag(LDValue.of("on"), 1);

        FlagEvaluator.Exposure returned = evaluator.exposure(text, LDValue.of("off"), LDValueType.STRING);
        FlagEvaluator.Exposure wrongType = evaluator.exposure(text, LDValue.of(false), LDValueType.BOOLEAN);
        FlagEvaluator.Exposure unknown = evaluator.exposure(null, LDValue.of(false), LDValueType.BOOLEAN);

        assertEquals(LDValue.of("on"), returned.value);
        assertEquals(1, returned.variation);
        assertEquals(7, returned.flagVersion);
        assertEquals(LDValue.of(false), wrongType.value);
        assertEquals(EvaluationDetail.NO_VARIATION, wrongType.variation);
        assertEquals(FlagEvaluator.NO_VERSION, unknown.flagVersion);
    }
}
