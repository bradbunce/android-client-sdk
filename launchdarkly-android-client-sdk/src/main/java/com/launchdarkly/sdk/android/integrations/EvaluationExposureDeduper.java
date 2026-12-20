package com.launchdarkly.sdk.android.integrations;

import com.launchdarkly.sdk.clientcore.ExposureWindows;

/**
 * Decides whether a hook should be told about an evaluation, so that repeated evaluations resolving
 * to the same result do not invoke the hook again within a time window.
 * <p>
 * This class is not stable, and not subject to any backwards compatibility guarantees or semantic versioning.
 * It is experimental. Subclassing it to change which evaluations are deduplicated is supported, but the shape
 * it is subclassed through, and the components of {@link EvaluationExposureKey} a subclass reasons about, may
 * change.
 * <p>
 * Deduplication is opt-in per hook: a hook is told about every evaluation until you wrap it in a
 * {@link DedupingHook}, which is what consults a deduper.
 *
 * <pre><code>
 *     Components.hooks()
 *         .addHook(new MetricsHook())                        // told about every evaluation
 *         .addHook(new DedupingHook(new ObservabilityHook())) // default window
 *         .addHook(new DedupingHook(new TelemetryHook(), 30_000))
 *         .addHook(new DedupingHook(new ExperimentHook(), sharedDeduper))
 * </code></pre>
 * <p>
 * This class is the SDK's implementation: it remembers the result each flag last reported, and tells
 * the hook about the flag again as soon as that result changes, or once the window elapses while it
 * stays the same. Tracking one result per flag rather than every result seen keeps a flag that flips
 * back and forth from hiding the flips, and holds one record per flag the application evaluates, so
 * the window is the only thing there is to configure.
 * <p>
 * A deduper is consulted once per evaluation, before the series opens, so a suppressed evaluation
 * invokes neither {@code beforeEvaluation} nor {@code afterEvaluation}. Implementations must be
 * thread-safe, because evaluations may be made from any thread. Give each hook its own instance
 * unless you intend hooks to share a window: the first hook to be told about an exposure starts the
 * window that suppresses the rest.
 */
public class EvaluationExposureDeduper {
    /**
     * The dedupe window used by a deduper built without a window of its own: 10 minutes, in
     * milliseconds.
     */
    public static final int DEFAULT_WINDOW_MILLIS = 600_000;

    // The last result reported for each flag, per environment. Entries stay until reset().
    private final ExposureWindows<EvaluationExposureKey> windows;

    /**
     * Creates a deduper with a window of {@link #DEFAULT_WINDOW_MILLIS}.
     */
    public EvaluationExposureDeduper() {
        this(DEFAULT_WINDOW_MILLIS);
    }

    /**
     * @param windowMillis the dedupe window in milliseconds; zero or negative disables
     *                     deduplication, so every evaluation reaches the hook
     */
    public EvaluationExposureDeduper(int windowMillis) {
        this.windows = new ExposureWindows<>(windowMillis);
    }

    /**
     * Returns whether the hook should be told about the evaluation identified by the given key, and
     * if so starts a new dedupe window for the flag.
     * <p>
     * {@link DedupingHook} calls this once per evaluation. This implementation answers true when the flag
     * is reporting a different result than it last did, and when the window has elapsed on the result
     * it is repeating. See {@link EvaluationExposureKey} for what makes two evaluations the same
     * result. A reading earlier than the one the window started at counts as the window having elapsed.
     *
     * @param key the key identifying the evaluation result
     * @param nowMillis a reading of a clock that counts from an arbitrary point, in milliseconds.
     *                  {@link DedupingHook} passes {@code SystemClock.elapsedRealtime()}, so that
     *                  correcting the device clock cannot stretch a window. Only differences between
     *                  readings are meaningful: this is not a time of day, and comparing it with
     *                  {@code System.currentTimeMillis()} is a mistake.
     * @return true if the hook should observe this evaluation, false if it should be suppressed
     */
    public synchronized boolean shouldRecord(EvaluationExposureKey key, long nowMillis) {
        return windows.shouldRecord(key.getMobileKeyHash(), key.getFlagKey(), key, nowMillis);
    }

    /**
     * Clears all recorded exposures, so the next evaluation of each is reported again.
     * {@link DedupingHook} calls this when the evaluation context changes.
     */
    public synchronized void reset() {
        windows.reset();
    }
}
