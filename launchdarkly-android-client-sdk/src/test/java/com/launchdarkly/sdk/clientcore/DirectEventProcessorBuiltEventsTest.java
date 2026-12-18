package com.launchdarkly.sdk.clientcore;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.launchdarkly.sdk.LDValue;
import com.launchdarkly.sdk.android.EventProcessorTestBase;
import com.launchdarkly.sdk.android.subsystems.HttpConfiguration;
import com.launchdarkly.sdk.internal.events.Event;
import com.launchdarkly.testhelpers.httptest.HttpServer;

import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The entry points for events an SDK builds itself, which the Java client-side SDK records everything
 * through: {@link DirectEventProcessor#recordEvaluationEvent(Event.FeatureRequest)} and
 * {@link DirectEventProcessor#recordEvent}.
 */
public class DirectEventProcessorBuiltEventsTest extends EventProcessorTestBase {
    private final List<DirectEventProcessor> processors = new ArrayList<>();

    @After
    public void closeProcessors() throws IOException {
        for (DirectEventProcessor p : processors) {
            p.close();
        }
    }

    private DirectEventProcessor makeProcessor(HttpServer server) {
        DirectEventProcessor p = new DirectEventProcessor(
                new OutboundEventBuffer(false, Collections.emptyList(), true, 100, logging.logger),
                EventStore.inMemory(100, logging.logger),
                null,
                new AnalyticsEventSender(httpProperties(
                        new HttpConfiguration(2000, Collections.emptyMap(), null, false)),
                        false, logging.logger),
                new DeliveryRetryState(NO_PERIODIC_FLUSH_MILLIS),
                server.getUri(),
                null,
                100,
                false,
                NO_PERIODIC_FLUSH_MILLIS,
                NO_PERIODIC_FLUSH_MILLIS,
                DirectEventProcessor.DEFAULT_CLOSE_BUDGET_MILLIS,
                DirectEventProcessor.Pacing.NONE,
                false,
                false,
                EventTasks.makeEventsTaskExecutor(),
                EventTasks.makeEventsCommitExecutor(),
                EventTasks.makeDiagnosticsTaskExecutor(),
                logging.logger);
        processors.add(p);
        return p;
    }

    private static Event.FeatureRequest evaluation(String key, long creationDate, boolean trackEvents,
                                                   Long debugEventsUntilDate, long samplingRatio,
                                                   boolean excludeFromSummaries) {
        return new Event.FeatureRequest(creationDate, key, CONTEXT, 1, 0, LDValue.of(true), LDValue.of(false),
                null, null, trackEvents, debugEventsUntilDate, false, samplingRatio, excludeFromSummaries);
    }

    private static List<String> keysOfKind(List<LDValue> events, String kind) {
        List<String> keys = new ArrayList<>();
        for (LDValue e : events) {
            if (kind.equals(e.get("kind").stringValue())) {
                keys.add(e.get("key").stringValue());
            }
        }
        return keys;
    }

    private static LDValue summaryFeatures(List<LDValue> events) {
        for (LDValue e : events) {
            if ("summary".equals(e.get("kind").stringValue())) {
                return e.get("features");
            }
        }
        return LDValue.ofNull();
    }

    @Test
    public void anUntrackedEvaluationIsOnlyCounted() throws Exception {
        try (HttpServer server = startEventsServer()) {
            DirectEventProcessor p = makeProcessor(server);
            p.recordEvaluationEvent(evaluation("untracked", 1000, false, null, 1, false));
            List<LDValue> events = flushAndCollect(p, server);
            assertEquals(Collections.emptyList(), keysOfKind(events, "feature"));
            assertEquals(1, summaryCountFor(events, "untracked"));
        }
    }

    @Test
    public void aTrackedEvaluationKeepsItsCreationDate() throws Exception {
        try (HttpServer server = startEventsServer()) {
            DirectEventProcessor p = makeProcessor(server);
            p.recordEvaluationEvent(evaluation("tracked", 1234, true, null, 1, false));
            List<LDValue> events = flushAndCollect(p, server);
            assertEquals(1234, requireEventOfKind(events, "feature").get("creationDate").longValue());
            assertEquals(1, summaryCountFor(events, "tracked"));
        }
    }

    @Test
    public void aSampledOutEvaluationIsCountedButNotSent() throws Exception {
        try (HttpServer server = startEventsServer()) {
            DirectEventProcessor p = makeProcessor(server);
            long future = System.currentTimeMillis() + 600_000;
            p.recordEvaluationEvent(evaluation("sampled-out", 1000, true, future, 0, false));
            List<LDValue> events = flushAndCollect(p, server);
            assertEquals(Collections.emptyList(), keysOfKind(events, "feature"));
            assertEquals(Collections.emptyList(), keysOfKind(events, "debug"));
            assertEquals(1, summaryCountFor(events, "sampled-out"));
        }
    }

    @Test
    public void anExcludedEvaluationIsSentButNotCounted() throws Exception {
        try (HttpServer server = startEventsServer()) {
            DirectEventProcessor p = makeProcessor(server);
            p.recordEvaluationEvent(evaluation("excluded", 1000, true, null, 1, true));
            p.recordEvaluationEvent(evaluation("counted", 1000, false, null, 1, false));
            List<LDValue> events = flushAndCollect(p, server);
            assertEquals(Collections.singletonList("excluded"), keysOfKind(events, "feature"));
            assertTrue(summaryFeatures(events).get("excluded").isNull());
            assertFalse(summaryFeatures(events).get("counted").isNull());
        }
    }

    @Test
    public void aDebuggedEvaluationAddsADebugEvent() throws Exception {
        try (HttpServer server = startEventsServer()) {
            DirectEventProcessor p = makeProcessor(server);
            long future = System.currentTimeMillis() + 600_000;
            p.recordEvaluationEvent(evaluation("debugged", 1000, false, future, 1, false));
            List<LDValue> events = flushAndCollect(p, server);
            assertEquals(Collections.singletonList("debugged"), keysOfKind(events, "debug"));
            assertEquals(Collections.emptyList(), keysOfKind(events, "feature"));
        }
    }

    @Test
    public void builtIdentifyAndCustomEventsKeepTheirCreationDates() throws Exception {
        try (HttpServer server = startEventsServer()) {
            DirectEventProcessor p = makeProcessor(server);
            p.recordEvent(new Event.Identify(1111, CONTEXT));
            p.recordEvent(new Event.Custom(2222, "my-event", CONTEXT, LDValue.of(1), null));
            List<LDValue> events = flushAndCollect(p, server);
            assertEquals(1111, requireEventOfKind(events, "identify").get("creationDate").longValue());
            assertEquals(2222, requireEventOfKind(events, "custom").get("creationDate").longValue());
        }
    }

    @Test
    public void nullEventsAndContextsAreIgnored() throws Exception {
        try (HttpServer server = startEventsServer()) {
            DirectEventProcessor p = makeProcessor(server);
            p.recordEvaluationEvent(null);
            p.recordEvaluationEvent(new Event.FeatureRequest(1000, "no-context", null, 1, 0, LDValue.of(true),
                    LDValue.of(false), null, null, true, null, false));
            p.recordEvent(null);
            p.recordEvent(new Event.Identify(1000, null));
            p.recordEvent(new Event.Custom(1000, "kept", CONTEXT, LDValue.ofNull(), null));
            List<LDValue> events = flushAndCollect(p, server);
            assertEquals(1, events.size());
            assertEquals("kept", events.get(0).get("key").stringValue());
        }
    }

    @Test
    public void nothingIsRecordedOnceClosed() throws Exception {
        try (HttpServer server = startEventsServer()) {
            DirectEventProcessor p = makeProcessor(server);
            p.close();
            p.recordEvaluationEvent(evaluation("after-close", 1000, true, null, 1, false));
            p.recordEvent(new Event.Identify(1000, CONTEXT));
            server.getRecorder().requireNoRequests(200, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }
}
