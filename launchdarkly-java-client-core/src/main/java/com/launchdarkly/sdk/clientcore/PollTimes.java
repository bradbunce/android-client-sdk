package com.launchdarkly.sdk.clientcore;

import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.json.JsonSerialization;

import java.util.concurrent.ConcurrentHashMap;

/**
 * The time of the last poll for each context, shared by an SDK's polling sources so that polling is rate limited
 * across them (CONNMODE 3.1.1): when a polling synchronizer starts, its first poll waits until one poll interval
 * has passed since the last poll for the same context, whichever source made it. One instance lives as long as
 * the SDK, across data source rebuilds. The times are in memory only. Internal: not part of either SDK's public
 * API.
 */
public final class PollTimes {
    private final ConcurrentHashMap<String, Long> lastPollMillis = new ConcurrentHashMap<>();

    /**
     * The poll time of one context. Contexts are told apart by all of their attributes, not only their keys.
     *
     * @param context the context the polls are for
     * @return its poll time
     */
    public ForContext forContext(LDContext context) {
        return new ForContext(Digests.hexDigest(JsonSerialization.serialize(context), 16));
    }

    /** The poll time of one context. */
    public final class ForContext {
        private final String key;

        private ForContext(String key) {
            this.key = key;
        }

        /** @return the time of the last poll for this context, in epoch milliseconds, or null if none */
        public Long lastPollMillis() {
            return lastPollMillis.get(key);
        }

        /**
         * Records a poll for this context.
         *
         * @param nowMillis the time of the poll, in epoch milliseconds
         */
        public void record(long nowMillis) {
            lastPollMillis.put(key, nowMillis);
        }

        /**
         * How long a poll must wait so that one interval passes since the last poll for this context.
         *
         * @param intervalMillis the poll interval
         * @param nowMillis      the current time, in epoch milliseconds
         * @return the wait in milliseconds: 0 if there was no poll, or it was an interval or more ago
         */
        public long delayBeforePollMillis(long intervalMillis, long nowMillis) {
            Long last = lastPollMillis();
            if (last == null) {
                return 0;
            }
            return Math.min(intervalMillis, Math.max(0, intervalMillis - (nowMillis - last)));
        }
    }
}
