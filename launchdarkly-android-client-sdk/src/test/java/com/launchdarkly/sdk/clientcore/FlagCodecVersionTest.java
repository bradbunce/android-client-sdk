package com.launchdarkly.sdk.clientcore;

import static org.junit.Assert.assertEquals;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.fdv2.ChangeSet;
import com.launchdarkly.sdk.internal.GsonHelpers;
import com.launchdarkly.sdk.internal.fdv2.sources.FDv2ChangeSet;

import org.junit.Test;

import java.util.Collections;
import java.util.Map;

/** A codec can take a flag's version from the put-object envelope. */
public class FlagCodecVersionTest {
    private static final FlagCodec<String> VERSIONED = new FlagCodec<String>() {
        @Override
        public String fromPut(String key, String objectJson) {
            return "unversioned";
        }

        @Override
        public String fromPut(String key, int version, String objectJson) {
            return key + "@" + version + ":" + objectJson;
        }

        @Override
        public String deleted(String key, int version) {
            return "deleted";
        }

        @Override
        public Map<String, String> fromFDv1Flags(String json) {
            return Collections.emptyMap();
        }
    };

    @Test
    public void thePutObjectsVersionReachesTheCodec() throws Exception {
        FDv2ChangeSet raw = new FDv2ChangeSet(FDv2ChangeSet.FDv2ChangeSetType.PARTIAL,
                Collections.singletonList(new FDv2ChangeSet.FDv2Change(FDv2ChangeSet.FDv2ChangeType.PUT,
                        "flag-eval", "f", 7, GsonHelpers.gsonInstance().toJsonTree(
                                Collections.singletonMap("value", true)))),
                null);
        ChangeSet<Map<String, String>> changeSet = FDv2ChangeSets.toChangeSet(raw, VERSIONED, LDLogger.none());
        assertEquals("f@7:{\"value\":true}", changeSet.getData().get("f"));
    }

    @Test
    public void byDefaultTheVersionIsIgnored() throws Exception {
        assertEquals("{}", FDv2ServerHeadersTest.CODEC.fromPut("f", 3, "{}"));
    }
}
