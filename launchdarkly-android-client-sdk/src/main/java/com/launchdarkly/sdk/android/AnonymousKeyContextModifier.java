package com.launchdarkly.sdk.android;

import androidx.annotation.NonNull;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.clientcore.AnonymousKeys;

/**
 * A {@link IContextModifier} that will set the key of anonymous contexts to a randomly
 * generated one.  Generated keys are persisted and consistent for a given context kind
 * across calls to {@link #modifyContext(LDContext)}.
 */
final class AnonymousKeyContextModifier implements IContextModifier {

    @NonNull private final AnonymousKeys anonymousKeys;
    private final boolean generateAnonymousKeys;

    public AnonymousKeyContextModifier(
            @NonNull PersistentDataStoreWrapper persistentData,
            boolean generateAnonymousKeys
    ) {
        this.anonymousKeys = new AnonymousKeys(persistentData.getClientStorage());
        this.generateAnonymousKeys = generateAnonymousKeys;
    }

    public LDContext modifyContext(LDContext context) {
        return generateAnonymousKeys ? anonymousKeys.withGeneratedKeys(context) : context;
    }
}
