package com.launchdarkly.sdk.clientcore;

import com.launchdarkly.logging.LDLogger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Registers plugins for both SDKs (PLUGIN 1.2), with the SDK supplying its own plugin and hook types: each
 * plugin's hooks are collected before any plugin registers (1.2.4), added in one step, then each plugin
 * registers in configuration order (1.2.3), and afterwards each is told how the batch went (1.2.6). A plugin
 * whose {@code getHooks} throws contributes no hooks and isn't registered. A failing plugin never stops the
 * others. Internal: not part of either SDK's public API.
 */
public final class PluginRegistration {
    private PluginRegistration() {}

    /** The name logged and reported for a plugin whose metadata can't be read. */
    public static final String UNKNOWN_PLUGIN_NAME = "unknown plugin";

    /**
     * The SDK's calls into one of its plugins.
     *
     * @param <P> the SDK's plugin type
     * @param <H> the SDK's hook type
     */
    public interface Calls<P, H> {
        /**
         * @param plugin the plugin
         * @return its name from its metadata; may throw
         */
        String nameOf(P plugin);

        /**
         * @param plugin the plugin
         * @return the hooks it contributes, or null for none
         * @throws Exception from the plugin
         */
        List<H> hooksOf(P plugin) throws Exception;

        /**
         * @param plugin the plugin to register with the client
         * @throws Exception from the plugin
         */
        void register(P plugin) throws Exception;
    }

    /**
     * Adds hooks to the client's hooks.
     *
     * @param <H> the SDK's hook type
     */
    public interface HookSink<H> {
        /**
         * @param hooks the hooks, appended after those already there (1.2.5)
         */
        void addHooks(List<H> hooks);
    }

    /**
     * Calls a plugin's {@code onPluginsReady} with the SDK's own result type.
     *
     * @param <P> the SDK's plugin type
     */
    public interface ReadyCall<P> {
        /**
         * @param plugin the plugin
         * @throws Exception from the plugin
         */
        void onPluginsReady(P plugin) throws Exception;
    }

    /** One plugin that failed to register, for the SDK's {@code RegistrationCompleteResult}. */
    public static final class Failure {
        private final String pluginName;
        private final String message;
        private final Throwable cause;

        Failure(String pluginName, String message, Throwable cause) {
            this.pluginName = pluginName;
            this.message = message;
            this.cause = cause;
        }

        /** @return the plugin's name */
        public String getPluginName() {
            return pluginName;
        }

        /** @return the exception's message, or null */
        public String getMessage() {
            return message;
        }

        /** @return the exception */
        public Throwable getCause() {
            return cause;
        }
    }

    /**
     * Collects the plugins' hooks, adds them in one step, so a series starting on another thread never sees
     * them half added, and then registers each plugin.
     *
     * @param plugins the plugins, in configuration order
     * @param calls the SDK's calls into a plugin
     * @param hooks where the plugins' hooks go
     * @param logger for errors
     * @param <P> the SDK's plugin type
     * @param <H> the SDK's hook type
     * @return the failures, empty if every plugin registered
     */
    public static <P, H> List<Failure> register(List<P> plugins, Calls<P, H> calls, HookSink<H> hooks,
            LDLogger logger) {
        List<Failure> failures = new ArrayList<>();
        List<H> hooksToAdd = new ArrayList<>();
        List<P> toRegister = new ArrayList<>();
        for (P plugin : plugins) {
            List<H> pluginHooks;
            try {
                pluginHooks = calls.hooksOf(plugin);
            } catch (Exception e) {
                failures.add(failed(plugin, calls, "getHooks", e, logger));
                continue;
            }
            if (pluginHooks != null) {
                hooksToAdd.addAll(pluginHooks);
            }
            toRegister.add(plugin);
        }
        hooks.addHooks(Collections.unmodifiableList(hooksToAdd));
        for (P plugin : toRegister) {
            try {
                calls.register(plugin);
            } catch (Exception e) {
                failures.add(failed(plugin, calls, "register", e, logger));
            }
        }
        return failures;
    }

    /**
     * Calls each plugin's {@code onPluginsReady}; one that throws doesn't stop the others (1.2.6).
     *
     * @param plugins the plugins, in configuration order
     * @param calls the SDK's calls into a plugin, for its name
     * @param ready calls {@code onPluginsReady}
     * @param logger for errors
     * @param <P> the SDK's plugin type
     */
    public static <P> void notifyReady(List<P> plugins, Calls<P, ?> calls, ReadyCall<P> ready, LDLogger logger) {
        for (P plugin : plugins) {
            try {
                ready.onPluginsReady(plugin);
            } catch (Exception e) {
                failed(plugin, calls, "onPluginsReady", e, logger);
            }
        }
    }

    /**
     * @param plugin the plugin
     * @param calls the SDK's calls into a plugin
     * @param <P> the SDK's plugin type
     * @return its name, or {@link #UNKNOWN_PLUGIN_NAME} if its metadata throws or has no name
     */
    public static <P> String nameOf(P plugin, Calls<P, ?> calls) {
        try {
            String name = calls.nameOf(plugin);
            return name == null ? UNKNOWN_PLUGIN_NAME : name;
        } catch (Exception e) {
            return UNKNOWN_PLUGIN_NAME;
        }
    }

    private static <P> Failure failed(P plugin, Calls<P, ?> calls, String method, Exception e, LDLogger logger) {
        String name = nameOf(plugin, calls);
        logger.error("Plugin \"{}\" threw an exception from {}: {}", name, method, e.toString());
        return new Failure(name, e.getMessage(), e);
    }
}
