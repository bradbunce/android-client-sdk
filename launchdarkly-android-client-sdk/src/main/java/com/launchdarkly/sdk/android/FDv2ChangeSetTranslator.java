package com.launchdarkly.sdk.android;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.android.DataModel.Flag;
import com.launchdarkly.sdk.clientcore.FDv2ChangeSets;
import com.launchdarkly.sdk.fdv2.ChangeSet;
import com.launchdarkly.sdk.internal.fdv2.sources.FDv2ChangeSet;
import com.launchdarkly.sdk.json.SerializationException;

import java.util.Map;

/**
 * Translates internal FDv2 changesets into the Android SDK data model format, through
 * java-client-core's {@link FDv2ChangeSets} with Android's {@link Flag}.
 * <p>
 * The Android client SDK handles flags only; segments and other server-only kinds are
 * skipped. Each PUT change is deserialized into a {@link Flag} and each DELETE change is
 * represented as a deleted-item placeholder.
 */
final class FDv2ChangeSetTranslator {
    private FDv2ChangeSetTranslator() {}

    /**
     * Converts an internal {@link FDv2ChangeSet} to an Android {@link ChangeSet}.
     *
     * @param changeset the FDv2 changeset to convert
     * @param logger    logger for diagnostic messages
     * @return a ChangeSet containing the converted flag data
     * @throws SerializationException if a PUT payload cannot be deserialized as a Flag
     */
    static ChangeSet<Map<String, Flag>> toChangeSet(
            FDv2ChangeSet changeset,
            LDLogger logger) throws SerializationException {
        return FDv2ChangeSets.toChangeSet(changeset, AndroidFlagCodec.INSTANCE, logger);
    }
}
