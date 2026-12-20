package com.launchdarkly.sdk.clientcore;

import java.util.HashMap;
import java.util.Map;

/**
 * The dedupe windows behind each SDK's {@code EvaluationExposureDeduper}: the result each flag last reported, per
 * environment, and when. A flag is reported again as soon as its result changes, or once the window has elapsed
 * while the result stays the same. One record per flag, rather than one per result seen, means a flag that flips
 * back and forth is reported at every flip, and memory grows with the flags evaluated, not with time. Thread-safe.
 * Internal: not part of either SDK's public API.
 *
 * @param <K> the SDK's exposure key, compared whole with {@code equals}, so a component added to it is compared
 *            without changes here
 */
public final class ExposureWindows<K> {
    private final long windowMillis;

    // By environment, then flag key. The environment is part of a flag's identity because one hook can be
    // registered with clients for several environments: if they shared a record, each would look to the other
    // like a changed result, and neither would ever be suppressed. Entries stay until reset().
    private final Map<String, Map<String, LastReported<K>>> lastReported = new HashMap<>();

    /**
     * @param windowMillis the window in milliseconds; zero or negative turns deduplication off
     */
    public ExposureWindows(long windowMillis) {
        this.windowMillis = windowMillis;
    }

    /**
     * Returns whether an evaluation should be reported, and if so starts a new window for its flag. A reading
     * earlier than the one the window started at counts as the window having elapsed, so a clock set backwards
     * cannot extend a window.
     *
     * @param environment identifies the environment, such as a hash of its credential
     * @param flagKey the flag evaluated
     * @param key the evaluation's result
     * @param nowMillis a clock reading in milliseconds; only differences between readings matter
     * @return true if the evaluation should be reported, false if it repeats a result inside the window
     */
    public synchronized boolean shouldRecord(String environment, String flagKey, K key, long nowMillis) {
        if (windowMillis <= 0) {
            return true;
        }
        Map<String, LastReported<K>> flags = lastReported.get(environment);
        if (flags == null) {
            flags = new HashMap<>();
            lastReported.put(environment, flags);
        }
        LastReported<K> reported = flags.get(flagKey);
        if (reported == null) {
            flags.put(flagKey, new LastReported<>(key, nowMillis));
            return true;
        }
        long elapsed = nowMillis - reported.atMillis;
        if (elapsed >= 0 && elapsed < windowMillis && reported.key.equals(key)) {
            return false;
        }
        reported.key = key;
        reported.atMillis = nowMillis;
        return true;
    }

    /** Forgets every result, so the next evaluation of each flag is reported. */
    public synchronized void reset() {
        lastReported.clear();
    }

    /** Mutable, so a flag costs one record however often its result changes. */
    private static final class LastReported<K> {
        private K key;
        private long atMillis;

        LastReported(K key, long atMillis) {
            this.key = key;
            this.atMillis = atMillis;
        }
    }
}
