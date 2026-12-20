package com.launchdarkly.sdk.clientcore;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.fdv2.ChangeSet;
import com.launchdarkly.sdk.fdv2.ChangeSetType;
import com.launchdarkly.sdk.fdv2.Selector;
import com.launchdarkly.sdk.internal.fdv2.sources.FDv2ChangeSet;
import com.launchdarkly.sdk.internal.fdv2.sources.FDv2ChangeSet.FDv2Change;
import com.launchdarkly.sdk.internal.fdv2.sources.FDv2ChangeSet.FDv2ChangeType;
import com.launchdarkly.sdk.json.SerializationException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Translates java-sdk-internal's FDv2 change sets into a client SDK's flags. Internal: not part of either
 * SDK's public API.
 * <p>
 * A client SDK holds flags only, so other kinds are skipped. Each put becomes a flag through the SDK's
 * {@link FlagCodec}, and each delete a deleted-flag placeholder.
 */
public final class FDv2ChangeSets {
    private static final String FLAG_EVAL_KIND = "flag-eval";

    private FDv2ChangeSets() {}

    /**
     * @throws SerializationException if a put's object is not a flag
     */
    public static <F> ChangeSet<Map<String, F>> toChangeSet(FDv2ChangeSet changeset, FlagCodec<F> codec,
                                                            LDLogger logger) throws SerializationException {
        return toChangeSet(changeset, null, codec, logger);
    }

    /**
     * @param environmentId the environment ID from {@code x-ld-envid}, or null
     * @throws SerializationException if a put's object is not a flag
     */
    public static <F> ChangeSet<Map<String, F>> toChangeSet(FDv2ChangeSet changeset, String environmentId,
                                                            FlagCodec<F> codec, LDLogger logger)
            throws SerializationException {
        ChangeSetType changeSetType;
        switch (changeset.getType()) {
            case FULL:
                changeSetType = ChangeSetType.Full;
                break;
            case PARTIAL:
                changeSetType = ChangeSetType.Partial;
                break;
            case NONE:
                changeSetType = ChangeSetType.None;
                break;
            default:
                throw new IllegalArgumentException("Unknown FDv2ChangeSetType: " + changeset.getType());
        }

        Map<String, F> flags = new LinkedHashMap<>();
        for (FDv2Change change : changeset.getChanges()) {
            if (!FLAG_EVAL_KIND.equals(change.getKind())) {
                logger.debug("Skipping non-flag data kind '{}' in FDv2 changeset", change.getKind());
                continue;
            }
            F flag;
            if (change.getType() == FDv2ChangeType.PUT) {
                if (change.getObject() == null) {
                    logger.warn("FDv2 PUT for flag '{}' is missing object data; skipping", change.getKey());
                    continue;
                }
                flag = codec.fromPut(change.getKey(), change.getVersion(), change.getObject().toString());
            } else {
                flag = codec.deleted(change.getKey(), change.getVersion());
            }
            flags.put(change.getKey(), flag);
        }

        Selector selector = changeset.getSelector() != null ? changeset.getSelector() : Selector.EMPTY;
        return new ChangeSet<>(changeSetType, selector, flags, environmentId, true);
    }
}
