package com.launchdarkly.sdk.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.launchdarkly.sdk.android.DataModel.Flag;
import com.launchdarkly.sdk.android.subsystems.FDv2SourceResult;
import com.launchdarkly.sdk.clientcore.AwaitFuture;
import com.launchdarkly.sdk.clientcore.SourceResult;
import com.launchdarkly.sdk.fdv2.ChangeSet;
import com.launchdarkly.sdk.fdv2.ChangeSetType;
import com.launchdarkly.sdk.fdv2.Selector;
import com.launchdarkly.sdk.fdv2.SourceResultType;
import com.launchdarkly.sdk.fdv2.SourceSignal;

import org.junit.Test;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class FDv2ResultsTest {
    private static ChangeSet<Map<String, Flag>> changeSet() {
        return new ChangeSet<>(ChangeSetType.Full, Selector.make(1, "s"), new HashMap<String, Flag>(), null, true);
    }

    @Test
    public void aChangeSetPassesThroughWithoutACopy() {
        ChangeSet<Map<String, Flag>> cs = changeSet();
        FDv2SourceResult android = FDv2SourceResult.changeSet(cs, true);

        SourceResult<Flag> core = FDv2Results.toCore(android);
        assertEquals(SourceResultType.CHANGE_SET, core.getResultType());
        assertSame(cs, core.getChangeSet());
        assertTrue(core.isFdv1Fallback());
        assertNull(core.getStatus());

        FDv2SourceResult back = FDv2Results.toAndroid(core);
        assertSame(cs, back.getChangeSet());
        assertTrue(back.isFdv1Fallback());
        assertFalse(back.isResetThresholdMet());
    }

    @Test
    public void theResetThresholdIsKeptBothWays() {
        FDv2SourceResult android = FDv2SourceResult.changeSet(changeSet(), false).withResetThresholdMet();
        SourceResult<Flag> core = FDv2Results.toCore(android);
        assertTrue(core.isResetThresholdMet());
        assertTrue(FDv2Results.toAndroid(core).isResetThresholdMet());
    }

    @Test
    public void everyStatusMapsBothWays() {
        Exception error = new Exception("boom");
        FDv2SourceResult.Status[] statuses = {
                FDv2SourceResult.Status.goodbye("bye"),
                FDv2SourceResult.Status.interrupted(error),
                FDv2SourceResult.Status.terminalError(error),
                FDv2SourceResult.Status.shutdown()
        };
        SourceSignal[] signals = {
                SourceSignal.GOODBYE, SourceSignal.INTERRUPTED, SourceSignal.TERMINAL_ERROR, SourceSignal.SHUTDOWN
        };
        for (int i = 0; i < statuses.length; i++) {
            SourceResult<Flag> core = FDv2Results.toCore(FDv2SourceResult.status(statuses[i], i == 0));
            assertEquals(SourceResultType.STATUS, core.getResultType());
            assertEquals(signals[i], core.getStatus().getState());
            assertSame(statuses[i].getError(), core.getStatus().getError());
            assertEquals(statuses[i].getReason(), core.getStatus().getReason());
            assertEquals(i == 0, core.isFdv1Fallback());

            FDv2SourceResult back = FDv2Results.toAndroid(core);
            assertEquals(signals[i], back.getStatus().getState());
            assertSame(statuses[i].getError(), back.getStatus().getError());
            assertEquals(statuses[i].getReason(), back.getStatus().getReason());
        }
    }

    @Test
    public void nullResultsStayNull() {
        assertNull(FDv2Results.toCore((FDv2SourceResult) null));
        assertNull(FDv2Results.toAndroid((SourceResult<Flag>) null));
    }

    @Test
    public void synchronizersAdaptBothWays() throws Exception {
        final ChangeSet<Map<String, Flag>> cs = changeSet();
        final AtomicBoolean closed = new AtomicBoolean();
        com.launchdarkly.sdk.android.subsystems.Synchronizer android =
                new com.launchdarkly.sdk.android.subsystems.Synchronizer() {
                    @Override
                    public Future<FDv2SourceResult> next() {
                        return AwaitFuture.completed(FDv2SourceResult.changeSet(cs, false));
                    }

                    @Override
                    public String name() {
                        return "app-synchronizer";
                    }

                    @Override
                    public void close() throws IOException {
                        closed.set(true);
                    }
                };

        com.launchdarkly.sdk.clientcore.Synchronizer<Flag> core = FDv2Results.toCore(android);
        assertEquals("app-synchronizer", core.name());
        assertSame(cs, core.next().get().getChangeSet());

        com.launchdarkly.sdk.android.subsystems.Synchronizer again = FDv2Results.toAndroid(core);
        assertEquals("app-synchronizer", again.name());
        Future<FDv2SourceResult> next = again.next();
        assertTrue(next.isDone());
        assertFalse(next.isCancelled());
        assertSame(cs, next.get(1, TimeUnit.SECONDS).getChangeSet());
        again.close();
        assertTrue(closed.get());
    }

    @Test
    public void initializersAdaptBothWays() throws Exception {
        final AtomicBoolean closed = new AtomicBoolean();
        com.launchdarkly.sdk.android.subsystems.Initializer android =
                new com.launchdarkly.sdk.android.subsystems.Initializer() {
                    @Override
                    public Future<FDv2SourceResult> run() {
                        return AwaitFuture.completed(
                                FDv2SourceResult.status(FDv2SourceResult.Status.shutdown(), false));
                    }

                    @Override
                    public String name() {
                        return "app-initializer";
                    }

                    @Override
                    public void close() {
                        closed.set(true);
                    }
                };

        com.launchdarkly.sdk.android.subsystems.Initializer again = FDv2Results.toAndroid(FDv2Results.toCore(android));
        assertEquals("app-initializer", again.name());
        assertEquals(SourceSignal.SHUTDOWN, again.run().get().getStatus().getState());
        again.close();
        assertTrue(closed.get());
    }

    @Test
    public void cancellingTheAdaptedFutureCancelsTheSource() {
        FutureTask<FDv2SourceResult> source = new FutureTask<>(() -> null);
        Future<SourceResult<Flag>> mapped = new FDv2Results.Mapped<>(source, FDv2Results::toCore);
        assertFalse(mapped.isDone());
        assertTrue(mapped.cancel(true));
        assertTrue(mapped.isCancelled());
        assertTrue(source.isCancelled());
    }
}
