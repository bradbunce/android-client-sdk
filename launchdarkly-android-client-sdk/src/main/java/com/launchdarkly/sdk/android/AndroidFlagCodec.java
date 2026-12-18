package com.launchdarkly.sdk.android;

import com.launchdarkly.sdk.android.DataModel.Flag;
import com.launchdarkly.sdk.clientcore.FlagCodec;
import com.launchdarkly.sdk.json.SerializationException;

/** Builds Android's {@link Flag} from FDv2 data for java-client-core. */
final class AndroidFlagCodec implements FlagCodec<Flag> {
    static final AndroidFlagCodec INSTANCE = new AndroidFlagCodec();

    private AndroidFlagCodec() {}

    @Override
    public Flag fromPut(String key, String objectJson) throws SerializationException {
        Flag parsed = Flag.fromJson(objectJson);
        // The object's JSON has no "key": it is on the envelope.
        return new Flag(
                key,
                parsed.getValue(),
                parsed.getVersion(),
                parsed.getFlagVersion(),
                parsed.getVariation(),
                parsed.isTrackEvents(),
                parsed.isTrackReason(),
                parsed.getDebugEventsUntilDate(),
                parsed.getReason(),
                parsed.getPrerequisites()
        );
    }

    @Override
    public Flag deleted(String key, int version) {
        return Flag.deletedItemPlaceholder(key, version);
    }
}
