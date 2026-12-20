package com.launchdarkly.sdk.clientcore;

import com.launchdarkly.logging.LDLogger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Runs the stages and handlers of an SDK's hooks (HOOK spec), generic over the SDK's own hook type, which this
 * module cannot see. Each SDK's hook runner builds its series contexts and calls its hooks through the small
 * interfaces here; what it shares with the other SDK is how the stages are run:
 * <ul>
 * <li>{@code before} stages run in registration order and {@code after} stages in reverse (1.3.4); each hook's
 * series data flows from its {@code before} stage to its {@code after} stage (1.3.6), read-only, with null as
 * empty.</li>
 * <li>Stages that have only one side, such as {@code afterTrack}, and handlers run in registration order.</li>
 * <li>A hook that throws is logged at error level in the spec's wording and the operation goes on; a failed
 * {@code before} stage gives its {@code after} stage empty data (1.3.7, 1.3.7.1, 1.3.7.2).</li>
 * <li>A series runs the hooks it began with: hooks added meanwhile, alone or as a group, join the next one.</li>
 * </ul>
 * Internal: not part of either SDK's public API.
 *
 * @param <H> the SDK's hook type
 */
public final class HookStages<H> {
    /** Reads a hook's name, as its metadata gives it. */
    public interface NameReader<H> {
        /**
         * @param hook the hook
         * @return the name its metadata gives, which may be null or empty
         */
        String nameOf(H hook);
    }

    /** One hook's stage that returns series data. */
    public interface Before<H> {
        /**
         * @param hook the hook
         * @param seriesData the data the stage starts from
         * @return the data the stage returns
         */
        Map<String, Object> run(H hook, Map<String, Object> seriesData);
    }

    /** One hook's stage that ends a series, given the data that hook's {@code before} stage returned. */
    public interface After<H> {
        /**
         * @param hook the hook
         * @param seriesData the data its {@code before} stage returned
         */
        void run(H hook, Map<String, Object> seriesData);
    }

    /** One hook's stage or handler that takes no series data. */
    public interface Each<H> {
        /** @param hook the hook */
        void run(H hook);
    }

    /** What a hook is called in a log message when it has no usable name. */
    public static final String UNKNOWN_HOOK_NAME = "unknown hook";

    private static final Map<String, Object> EMPTY = Collections.emptyMap();

    private final LDLogger logger;
    private final NameReader<H> names;
    /**
     * Replaced rather than modified, so that a series reading it once on one thread sees every hook a caller on
     * another thread added, or none of them.
     */
    private volatile List<H> hooks;

    /**
     * @param logger where hook errors are logged
     * @param names reads each hook's name
     * @param initialHooks the hooks to run, in registration order
     */
    public HookStages(LDLogger logger, NameReader<H> names, Collection<? extends H> initialHooks) {
        this.logger = logger;
        this.names = names;
        this.hooks = Collections.unmodifiableList(new ArrayList<H>(initialHooks));
    }

    /**
     * Adds hooks, which the next series to begin runs. They become visible in one step, so a series beginning on
     * another thread runs all of them or none.
     *
     * @param hooksToAdd the hooks to add
     */
    public synchronized void addHooks(Collection<? extends H> hooksToAdd) {
        if (hooksToAdd.isEmpty()) {
            return;
        }
        List<H> updated = new ArrayList<>(hooks);
        updated.addAll(hooksToAdd);
        hooks = Collections.unmodifiableList(updated);
    }

    /** @return the hooks a series beginning now runs, in registration order; never modified */
    public List<H> snapshot() {
        return hooks;
    }

    /**
     * Begins a series: runs every hook's {@code before} stage, in registration order, starting from empty data.
     *
     * @param operation what the series is, as the log names it, such as {@link #evaluationOf(String)}
     * @param stage the stage's name, as the log names it
     * @param before runs one hook's stage
     * @return the series, to end with {@link Series#end(String, After)}
     */
    public Series begin(String operation, String stage, Before<H> before) {
        List<H> hooks = this.hooks;
        if (hooks.isEmpty()) {
            return new Series(hooks, operation, Collections.<Map<String, Object>>emptyList());
        }
        List<Map<String, Object>> data = new ArrayList<>(hooks.size());
        for (H hook : hooks) {
            Map<String, Object> result = EMPTY;
            try {
                Map<String, Object> returned = before.run(hook, EMPTY);
                if (returned != null) {
                    result = Collections.unmodifiableMap(returned);
                }
            } catch (Exception e) {
                logError(operation, "stage", stage, hook, e);
            }
            data.add(result);
        }
        return new Series(hooks, operation, data);
    }

    /**
     * Runs a stage that has no {@code before} side, such as {@code afterTrack}, on every hook in registration
     * order.
     *
     * @param operation what the stage is part of, as the log names it
     * @param stage the stage's name
     * @param each runs one hook's stage
     */
    public void runStage(String operation, String stage, Each<H> each) {
        runInOrder(hooks, operation, "stage", stage, each);
    }

    /**
     * Runs a handler on the given hooks in registration order. A handler that runs later, such as on an executor,
     * takes its {@link #snapshot()} when its operation happens.
     *
     * @param hooks the hooks, from {@link #snapshot()}
     * @param operation the operation the handler reports, as the log names it, such as "flag data update"
     * @param handler the handler's name
     * @param each runs one hook's handler
     */
    public void runHandler(List<H> hooks, String operation, String handler, Each<H> each) {
        runInOrder(hooks, operation, "handler", handler, each);
    }

    /**
     * @param flagKey the flag being evaluated
     * @return the operation an evaluation series is, as the log names it
     */
    public static String evaluationOf(String flagKey) {
        return "evaluation of flag \"" + flagKey + "\"";
    }

    /**
     * @param eventKey the event being tracked
     * @return the operation a track series is, as the log names it
     */
    public static String trackingOf(String eventKey) {
        return "tracking of event \"" + eventKey + "\"";
    }

    /** The operation an identify series is, as the log names it. The context is left out of the log. */
    public static final String IDENTIFY = "identify";

    /** A series under way: the hooks it began with and the data each one's {@code before} stage returned. */
    public final class Series {
        private final List<H> hooks;
        private final String operation;
        private final List<Map<String, Object>> data;

        private Series(List<H> hooks, String operation, List<Map<String, Object>> data) {
            this.hooks = hooks;
            this.operation = operation;
            this.data = data;
        }

        /** @return true if the series has no hooks, so ending it does nothing */
        public boolean isEmpty() {
            return hooks.isEmpty();
        }

        /**
         * Ends the series: runs every hook's {@code after} stage, in reverse registration order, each with the
         * data its {@code before} stage returned.
         *
         * @param stage the stage's name, as the log names it
         * @param after runs one hook's stage
         */
        public void end(String stage, After<H> after) {
            for (int i = hooks.size() - 1; i >= 0; i--) {
                H hook = hooks.get(i);
                try {
                    after.run(hook, data.get(i));
                } catch (Exception e) {
                    logError(operation, "stage", stage, hook, e);
                }
            }
        }
    }

    private void runInOrder(List<H> hooks, String operation, String kind, String name, Each<H> each) {
        for (H hook : hooks) {
            try {
                each.run(hook);
            } catch (Exception e) {
                logError(operation, kind, name, hook, e);
            }
        }
    }

    private void logError(String operation, String kind, String name, H hook, Exception e) {
        logger.error("During {}, {} \"{}\" of hook \"{}\" reported error: {}", operation, kind, name, nameOf(hook),
                e.toString());
    }

    private String nameOf(H hook) {
        try {
            String name = names.nameOf(hook);
            return (name == null || name.isEmpty()) ? UNKNOWN_HOOK_NAME : name;
        } catch (Exception e) {
            logger.error("Exception thrown getting metadata for hook. Unable to get hook name.");
            return UNKNOWN_HOOK_NAME;
        }
    }
}
