package com.launchdarkly.sdk.clientcore;

import com.launchdarkly.sdk.ContextMultiBuilder;
import com.launchdarkly.sdk.LDContext;

/**
 * Gives anonymous contexts a key generated for the device: one per context kind, kept in
 * {@link ClientStorage} so it stays the same across launches. Internal: not part of either SDK's public
 * API.
 */
public final class AnonymousKeys {
    private final ClientStorage storage;

    public AnonymousKeys(ClientStorage storage) {
        this.storage = storage;
    }

    /**
     * @param context a context
     * @return the context with each anonymous single-kind context's key replaced by the generated key for
     *         its kind; the same context if none is anonymous
     */
    public LDContext withGeneratedKeys(LDContext context) {
        if (context.isMultiple()) {
            boolean hasAnyAnon = false;
            for (int i = 0; i < context.getIndividualContextCount(); i++) {
                if (context.getIndividualContext(i).isAnonymous()) {
                    hasAnyAnon = true;
                    break;
                }
            }
            if (hasAnyAnon) {
                ContextMultiBuilder builder = LDContext.multiBuilder();
                for (int i = 0; i < context.getIndividualContextCount(); i++) {
                    LDContext c = context.getIndividualContext(i);
                    builder.add(c.isAnonymous() ? singleKindContextWithGeneratedKey(c) : c);
                }
                return builder.build();
            }
        } else if (context.isAnonymous()) {
            return singleKindContextWithGeneratedKey(context);
        }
        return context;
    }

    private LDContext singleKindContextWithGeneratedKey(LDContext context) {
        return LDContext.builderFromContext(context)
                .key(storage.getOrGenerateContextKey(context.getKind()))
                .build();
    }
}
