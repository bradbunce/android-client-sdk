package com.launchdarkly.sdk.clientcore;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.launchdarkly.sdk.android.LogCaptureRule;

import org.junit.Rule;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class PluginRegistrationTest {
    @Rule
    public LogCaptureRule logging = new LogCaptureRule();

    private final List<String> calls = new ArrayList<>();
    private final List<List<String>> hookBatches = new ArrayList<>();

    /** A plugin whose steps throw when asked to. */
    private static final class TestPlugin {
        final String name;
        final List<String> hooks;
        RuntimeException nameError, hooksError, registerError, readyError;

        TestPlugin(String name, String... hooks) {
            this.name = name;
            this.hooks = Arrays.asList(hooks);
        }
    }

    private final PluginRegistration.Calls<TestPlugin, String> pluginCalls =
            new PluginRegistration.Calls<TestPlugin, String>() {
                @Override
                public String nameOf(TestPlugin p) {
                    if (p.nameError != null) {
                        throw p.nameError;
                    }
                    return p.name;
                }

                @Override
                public List<String> hooksOf(TestPlugin p) {
                    calls.add("getHooks " + p.name);
                    if (p.hooksError != null) {
                        throw p.hooksError;
                    }
                    return p.hooks;
                }

                @Override
                public void register(TestPlugin p) {
                    calls.add("register " + p.name);
                    if (p.registerError != null) {
                        throw p.registerError;
                    }
                }
            };

    private List<PluginRegistration.Failure> register(TestPlugin... plugins) {
        return PluginRegistration.register(Arrays.asList(plugins), pluginCalls,
                hooks -> {
                    calls.add("addHooks " + hooks);
                    hookBatches.add(hooks);
                }, logging.logger);
    }

    @Test
    public void getsEveryPluginsHooksAndAddsThemInOneStepBeforeAnyRegisters() {
        List<PluginRegistration.Failure> failures = register(new TestPlugin("a", "a1", "a2"), new TestPlugin("b", "b1"));

        assertTrue(failures.isEmpty());
        assertEquals(Arrays.asList("getHooks a", "getHooks b", "addHooks [a1, a2, b1]", "register a", "register b"),
                calls);
        logging.assertNoErrorsLogged();
    }

    @Test
    public void nullHooksMeanNone() {
        TestPlugin p = new TestPlugin("a");
        PluginRegistration.register(Collections.singletonList(p), new PluginRegistration.Calls<TestPlugin, String>() {
            @Override
            public String nameOf(TestPlugin plugin) {
                return plugin.name;
            }

            @Override
            public List<String> hooksOf(TestPlugin plugin) {
                return null;
            }

            @Override
            public void register(TestPlugin plugin) {
                calls.add("register " + plugin.name);
            }
        }, hookBatches::add, logging.logger);

        assertEquals(Collections.singletonList(Collections.<String>emptyList()), hookBatches);
        assertEquals(Collections.singletonList("register a"), calls);
    }

    @Test
    public void aPluginWhoseGetHooksThrowsIsNotRegisteredAndIsAFailure() {
        TestPlugin bad = new TestPlugin("bad", "x");
        bad.hooksError = new IllegalStateException("no hooks");
        List<PluginRegistration.Failure> failures = register(bad, new TestPlugin("good", "g1"));

        assertEquals(Arrays.asList("getHooks bad", "getHooks good", "addHooks [g1]", "register good"), calls);
        assertEquals(1, failures.size());
        assertEquals("bad", failures.get(0).getPluginName());
        assertEquals("no hooks", failures.get(0).getMessage());
        assertSame(bad.hooksError, failures.get(0).getCause());
        logging.assertErrorLogged(
                "Plugin \"bad\" threw an exception from getHooks: java.lang.IllegalStateException: no hooks");
    }

    @Test
    public void aPluginWhoseRegisterThrowsIsAFailureAndTheOthersStillRegister() {
        TestPlugin bad = new TestPlugin("bad", "b1");
        bad.registerError = new RuntimeException("boom");
        List<PluginRegistration.Failure> failures = register(bad, new TestPlugin("good"));

        assertEquals(Arrays.asList("getHooks bad", "getHooks good", "addHooks [b1]", "register bad", "register good"),
                calls);
        assertEquals(1, failures.size());
        assertEquals("boom", failures.get(0).getMessage());
        logging.assertErrorLogged("Plugin \"bad\" threw an exception from register: java.lang.RuntimeException: boom");
    }

    @Test
    public void aPluginWhoseMetadataThrowsIsReportedAsUnknown() {
        TestPlugin bad = new TestPlugin(null);
        bad.nameError = new RuntimeException("no metadata");
        bad.registerError = new RuntimeException("boom");
        List<PluginRegistration.Failure> failures = register(bad);

        assertEquals(PluginRegistration.UNKNOWN_PLUGIN_NAME, failures.get(0).getPluginName());
        logging.assertErrorLogged("Plugin \"unknown plugin\" threw an exception from register");
        assertEquals(PluginRegistration.UNKNOWN_PLUGIN_NAME, PluginRegistration.nameOf(new TestPlugin(null), pluginCalls));
    }

    @Test
    public void everyPluginIsToldItIsReadyEvenIfOneThrows() {
        TestPlugin bad = new TestPlugin("bad");
        bad.readyError = new RuntimeException("not ready");
        TestPlugin good = new TestPlugin("good");
        List<String> ready = new ArrayList<>();
        PluginRegistration.notifyReady(Arrays.asList(bad, good), pluginCalls, p -> {
            ready.add(p.name);
            if (p.readyError != null) {
                throw p.readyError;
            }
        }, logging.logger);

        assertEquals(Arrays.asList("bad", "good"), ready);
        logging.assertErrorLogged(
                "Plugin \"bad\" threw an exception from onPluginsReady: java.lang.RuntimeException: not ready");
    }
}
