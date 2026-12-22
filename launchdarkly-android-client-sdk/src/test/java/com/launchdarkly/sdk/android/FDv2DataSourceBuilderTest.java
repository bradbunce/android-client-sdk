package com.launchdarkly.sdk.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.android.LDConfig.Builder.AutoEnvAttributes;
import com.launchdarkly.sdk.android.env.EnvironmentReporterBuilder;
import com.launchdarkly.sdk.android.env.IEnvironmentReporter;
import com.launchdarkly.sdk.android.subsystems.ClientContext;
import com.launchdarkly.sdk.android.subsystems.DataSource;
import com.launchdarkly.sdk.android.subsystems.DataSourceBuilder;
import com.launchdarkly.sdk.android.subsystems.HttpConfiguration;
import com.launchdarkly.sdk.android.subsystems.Initializer;
import com.launchdarkly.sdk.android.subsystems.Synchronizer;

import org.junit.Rule;
import org.junit.Test;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

public class FDv2DataSourceBuilderTest {

    private static final LDContext CONTEXT = LDContext.create("test-context");
    private static final IEnvironmentReporter ENV_REPORTER = new EnvironmentReporterBuilder().build();

    @Rule
    public LogCaptureRule logging = new LogCaptureRule();

    private ClientContext makeClientContext() {
        return makeClientContext(new HttpConfiguration(10_000, Collections.emptyMap(), null, false));
    }

    private ClientContext makeClientContext(HttpConfiguration http) {
        return makeClientContext(http, "mobile-key");
    }

    private ClientContext makeClientContext(String mobileKey) {
        return makeClientContext(new HttpConfiguration(10_000, Collections.emptyMap(), null, false), mobileKey);
    }

    private ClientContext makeClientContext(HttpConfiguration http, String mobileKey) {
        LDConfig config = new LDConfig.Builder(AutoEnvAttributes.Disabled).build();
        MockComponents.MockDataSourceUpdateSink sink = new MockComponents.MockDataSourceUpdateSink();
        ClientContext base = new ClientContext(
                mobileKey,
                ENV_REPORTER,
                logging.logger,
                config,
                sink,
                "default",
                false,
                CONTEXT,
                http,
                false,
                null,
                config.serviceEndpoints,
                false
        );
        return new ClientContextImpl(base, null, null, new MockPlatformState(), null, null);
    }

    @Test
    public void defaultBuilder_buildsFDv2DataSource() {
        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder();
        DataSource ds = builder.build(makeClientContext());
        assertNotNull(ds);
        assertTrue(ds instanceof FDv2DataSource);
    }

    @Test
    public void customModeTable_buildsCorrectly() {
        Map<ConnectionMode, ModeDefinition> customTable = new LinkedHashMap<>();
        customTable.put(ConnectionMode.POLLING, new ModeDefinition(
                Collections.<DataSourceBuilder<Initializer>>emptyList(),
                Collections.<DataSourceBuilder<Synchronizer>>singletonList(inputs -> null),
                null
        ));

        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder(customTable, ConnectionMode.POLLING);
        DataSource ds = builder.build(makeClientContext());
        assertNotNull(ds);
    }

    @Test
    public void startingMode_notInTable_throws() {
        Map<ConnectionMode, ModeDefinition> customTable = new LinkedHashMap<>();
        customTable.put(ConnectionMode.POLLING, new ModeDefinition(
                Collections.<DataSourceBuilder<Initializer>>emptyList(),
                Collections.<DataSourceBuilder<Synchronizer>>singletonList(inputs -> null),
                null
        ));

        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder(customTable, ConnectionMode.STREAMING);
        try {
            builder.build(makeClientContext());
            fail("Expected IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("not found in mode table"));
        }
    }

    @Test
    public void setActiveMode_buildUsesSpecifiedMode() {
        Map<ConnectionMode, ModeDefinition> customTable = new LinkedHashMap<>();
        customTable.put(ConnectionMode.STREAMING, new ModeDefinition(
                Collections.<DataSourceBuilder<Initializer>>singletonList(inputs -> null),
                Collections.<DataSourceBuilder<Synchronizer>>singletonList(inputs -> null),
                null
        ));
        customTable.put(ConnectionMode.POLLING, new ModeDefinition(
                Collections.<DataSourceBuilder<Initializer>>emptyList(),
                Collections.<DataSourceBuilder<Synchronizer>>singletonList(inputs -> null),
                null
        ));

        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder(customTable, ConnectionMode.STREAMING);
        builder.setActiveMode(ConnectionMode.POLLING, true);
        DataSource ds = builder.build(makeClientContext());
        assertNotNull(ds);
    }

    @Test
    public void setActiveMode_withoutInitializers_buildsWithEmptyInitializers() {
        Map<ConnectionMode, ModeDefinition> customTable = new LinkedHashMap<>();
        customTable.put(ConnectionMode.STREAMING, new ModeDefinition(
                Collections.<DataSourceBuilder<Initializer>>singletonList(inputs -> null),
                Collections.<DataSourceBuilder<Synchronizer>>singletonList(inputs -> null),
                null
        ));

        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder(customTable, ConnectionMode.STREAMING);
        builder.setActiveMode(ConnectionMode.STREAMING, false);
        DataSource ds = builder.build(makeClientContext());
        assertNotNull(ds);
    }

    @Test
    public void defaultBehavior_usesStartingMode() {
        Map<ConnectionMode, ModeDefinition> customTable = new LinkedHashMap<>();
        customTable.put(ConnectionMode.STREAMING, new ModeDefinition(
                Collections.<DataSourceBuilder<Initializer>>singletonList(inputs -> null),
                Collections.<DataSourceBuilder<Synchronizer>>singletonList(inputs -> null),
                null
        ));

        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder(customTable, ConnectionMode.STREAMING);
        DataSource ds = builder.build(makeClientContext());
        assertNotNull(ds);
    }

    @Test
    public void getModeDefinition_returnsCorrectDefinition() {
        ModeDefinition streamingDef = new ModeDefinition(
                Collections.<DataSourceBuilder<Initializer>>singletonList(inputs -> null),
                Collections.<DataSourceBuilder<Synchronizer>>singletonList(inputs -> null),
                null
        );
        ModeDefinition pollingDef = new ModeDefinition(
                Collections.<DataSourceBuilder<Initializer>>emptyList(),
                Collections.<DataSourceBuilder<Synchronizer>>singletonList(inputs -> null),
                null
        );

        Map<ConnectionMode, ModeDefinition> customTable = new LinkedHashMap<>();
        customTable.put(ConnectionMode.STREAMING, streamingDef);
        customTable.put(ConnectionMode.POLLING, pollingDef);

        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder(customTable, ConnectionMode.STREAMING);
        assertEquals(streamingDef, builder.getModeDefinition(ConnectionMode.STREAMING));
        assertEquals(pollingDef, builder.getModeDefinition(ConnectionMode.POLLING));
        assertNull(builder.getModeDefinition(ConnectionMode.OFFLINE));
    }

    @Test
    public void getModeDefinition_sameObjectUsedForEquivalenceCheck() {
        ModeDefinition sharedDef = new ModeDefinition(
                Collections.<DataSourceBuilder<Initializer>>emptyList(),
                Collections.<DataSourceBuilder<Synchronizer>>singletonList(inputs -> null),
                null
        );

        Map<ConnectionMode, ModeDefinition> customTable = new LinkedHashMap<>();
        customTable.put(ConnectionMode.STREAMING, sharedDef);
        customTable.put(ConnectionMode.POLLING, sharedDef);

        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder(customTable, ConnectionMode.STREAMING);
        // Identity check: same ModeDefinition object shared across modes enables 5.3.8 equivalence
        assertTrue(builder.getModeDefinition(ConnectionMode.STREAMING)
                == builder.getModeDefinition(ConnectionMode.POLLING));
    }

    @Test
    public void close_shutsDownSharedExecutor() {
        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder();
        // build() lazily creates the environment's executor
        builder.build(makeClientContext());

        // Access the executor via reflection to verify shutdown
        ScheduledExecutorService executor = getSharedExecutor(builder);
        assertNotNull(executor);
        assertFalse(executor.isShutdown());

        builder.close();
        assertTrue(executor.isShutdown());
    }

    @Test
    public void build_reusesSharedExecutorAcrossRebuilds() {
        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder();
        builder.build(makeClientContext());
        ScheduledExecutorService first = getSharedExecutor(builder);

        builder.build(makeClientContext());
        ScheduledExecutorService second = getSharedExecutor(builder);

        assertSame(first, second);
        assertFalse(first.isShutdown());
        builder.close();
    }

    @Test
    public void close_isIdempotent() {
        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder();
        builder.build(makeClientContext());

        builder.close();
        // second close should not throw
        builder.close();
    }

    private static ScheduledExecutorService getSharedExecutor(FDv2DataSourceBuilder builder) {
        return builder.executorFor("mobile-key");
    }

    @Test
    public void eachEnvironmentGetsItsOwnExecutor() {
        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder();
        builder.build(makeClientContext("key-1"));
        builder.build(makeClientContext("key-2"));
        ScheduledExecutorService first = builder.executorFor("key-1");
        ScheduledExecutorService second = builder.executorFor("key-2");

        assertNotNull(first);
        assertNotNull(second);
        assertTrue(first != second);
        builder.close();
        assertTrue(first.isShutdown());
        assertTrue(second.isShutdown());
    }

    @Test
    public void closeEnvironment_shutsDownOnlyThatEnvironmentsExecutor() {
        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder();
        builder.build(makeClientContext("key-1"));
        builder.build(makeClientContext("key-2"));
        ScheduledExecutorService first = builder.executorFor("key-1");
        ScheduledExecutorService second = builder.executorFor("key-2");

        builder.closeEnvironment("key-1");
        assertTrue(first.isShutdown());
        assertFalse(second.isShutdown());
        assertNull(builder.executorFor("key-1"));

        // A later build for the closed environment starts a new executor.
        builder.build(makeClientContext("key-1"));
        ScheduledExecutorService restarted = builder.executorFor("key-1");
        assertNotNull(restarted);
        assertFalse(restarted.isShutdown());

        builder.closeEnvironment("unknown-key"); // nothing to close
        builder.close();
    }

    @Test
    public void buildForMode_buildsTheModeItIsGivenWithoutInitializers() {
        java.util.List<ConnectionMode> builtModes = new java.util.ArrayList<>();
        java.util.List<Boolean> builtWithInitializers = new java.util.ArrayList<>();
        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder() {
            @Override
            void setActiveMode(ConnectionMode mode, boolean includeInitializers) {
                builtModes.add(mode);
                builtWithInitializers.add(includeInitializers);
                super.setActiveMode(mode, includeInitializers);
            }
        };
        DataSource ds = builder.buildForMode(makeClientContext(), ConnectionMode.POLLING, false);

        assertNotNull(ds);
        assertEquals(Collections.singletonList(ConnectionMode.POLLING), builtModes);
        assertEquals(Collections.singletonList(false), builtWithInitializers);
        builder.close();
    }

    // ---- Default mode table FDv1 fallback slot configuration ----

    @Test
    public void defaultModeTable_streamingHasFdv1Fallback() {
        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder();
        builder.build(makeClientContext());

        ModeDefinition streaming = builder.getModeDefinition(ConnectionMode.STREAMING);
        assertNotNull(streaming);
        assertEquals(2, streaming.getInitializers().size());
        assertEquals(2, streaming.getSynchronizers().size());
        assertNotNull(streaming.getFdv1FallbackSynchronizer());
    }

    @Test
    public void defaultModeTable_pollingHasFdv1Fallback() {
        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder();
        builder.build(makeClientContext());

        ModeDefinition polling = builder.getModeDefinition(ConnectionMode.POLLING);
        assertNotNull(polling);
        assertEquals(1, polling.getInitializers().size());
        assertEquals(1, polling.getSynchronizers().size());
        assertNotNull(polling.getFdv1FallbackSynchronizer());
    }

    @Test
    public void defaultModeTable_backgroundHasFdv1Fallback() {
        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder();
        builder.build(makeClientContext());

        ModeDefinition background = builder.getModeDefinition(ConnectionMode.BACKGROUND);
        assertNotNull(background);
        assertEquals(1, background.getInitializers().size());
        assertEquals(1, background.getSynchronizers().size());
        assertNotNull(background.getFdv1FallbackSynchronizer());
    }

    @Test
    public void defaultModeTable_offlineHasNoFdv1Fallback() {
        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder();
        builder.build(makeClientContext());

        ModeDefinition offline = builder.getModeDefinition(ConnectionMode.OFFLINE);
        assertNotNull(offline);
        assertEquals(1, offline.getInitializers().size());
        assertEquals(0, offline.getSynchronizers().size());
        assertNull(offline.getFdv1FallbackSynchronizer());
    }

    @Test
    public void defaultModeTable_oneShotHasNoFdv1Fallback() {
        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder();
        builder.build(makeClientContext());

        ModeDefinition oneShot = builder.getModeDefinition(ConnectionMode.ONE_SHOT);
        assertNotNull(oneShot);
        assertEquals(2, oneShot.getInitializers().size());
        assertEquals(0, oneShot.getSynchronizers().size());
        assertNull(oneShot.getFdv1FallbackSynchronizer());
    }

    @Test
    public void threeArgConstructor_retainsCustomResolutionTable() {
        ModeResolutionTable custom = new ModeResolutionTable(
                Collections.singletonList(
                        new ModeResolutionEntry(ModeState::isForeground, ConnectionMode.POLLING)),
                ConnectionMode.OFFLINE);
        Map<ConnectionMode, ModeDefinition> customTable = new LinkedHashMap<>();
        customTable.put(ConnectionMode.POLLING, new ModeDefinition(
                Collections.<DataSourceBuilder<Initializer>>emptyList(),
                Collections.<DataSourceBuilder<Synchronizer>>singletonList(inputs -> null),
                null
        ));
        customTable.put(ConnectionMode.OFFLINE, new ModeDefinition(
                Collections.<DataSourceBuilder<Initializer>>emptyList(),
                Collections.<DataSourceBuilder<Synchronizer>>emptyList(),
                null
        ));

        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder(
                customTable, ConnectionMode.OFFLINE, custom);
        assertSame(custom, builder.getResolutionTable());
        assertSame(ConnectionMode.OFFLINE, builder.getStartingMode());
        assertSame(ConnectionMode.POLLING,
                custom.resolve(new ModeState(true, true, false)));
    }

    @Test
    public void setActiveMode_notInTable_throws() {
        Map<ConnectionMode, ModeDefinition> customTable = new LinkedHashMap<>();
        customTable.put(ConnectionMode.STREAMING, new ModeDefinition(
                Collections.<DataSourceBuilder<Initializer>>emptyList(),
                Collections.<DataSourceBuilder<Synchronizer>>singletonList(inputs -> null),
                null
        ));

        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder(customTable, ConnectionMode.STREAMING);
        builder.setActiveMode(ConnectionMode.POLLING, true);
        try {
            builder.build(makeClientContext());
            fail("Expected IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("not found in mode table"));
        }
    }

    // ---- useReport warning when the data system is configured ----

    private long useReportWarnCount() {
        return logging.logCapture.getMessageStrings().stream()
                .filter(m -> m.contains("WARN") && m.contains("useReport"))
                .count();
    }

    @Test
    public void build_withUseReport_logsWarningOnce() {
        HttpConfiguration http = new HttpConfiguration(
                10_000, Collections.emptyMap(), null, true, false);
        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder();
        // build runs once per connection mode switch; the warning logs only once
        builder.build(makeClientContext(http));
        builder.build(makeClientContext(http));
        builder.close();

        assertEquals(1, useReportWarnCount());
    }

    @Test
    public void build_withoutUseReport_logsNoWarning() {
        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder();
        builder.build(makeClientContext());
        builder.close();

        assertEquals(0, useReportWarnCount());
    }

    @Test
    public void eachEnvironmentKeepsItsOwnPollTimes() {
        FDv2DataSourceBuilder builder = new FDv2DataSourceBuilder();
        LDContext context = LDContext.create("context-key");

        com.launchdarkly.sdk.clientcore.PollTimes first = builder.pollTimesFor("key-1");
        assertSame(first, builder.pollTimesFor("key-1"));
        assertSame(builder.pollTimesFor(null), builder.pollTimesFor(null));

        first.forContext(context).record(1_000_000);
        assertEquals(Long.valueOf(1_000_000), builder.pollTimesFor("key-1").forContext(context).lastPollMillis());
        assertNull(builder.pollTimesFor("key-2").forContext(context).lastPollMillis());
        assertNull(builder.pollTimesFor(null).forContext(context).lastPollMillis());

        // Closing an environment keeps its poll times, so a restart is still rate limited.
        builder.closeEnvironment("key-1");
        assertSame(first, builder.pollTimesFor("key-1"));
        builder.close();
    }
}
